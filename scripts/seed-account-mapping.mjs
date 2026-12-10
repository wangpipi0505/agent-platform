#!/usr/bin/env node
/**
 * U18 统一登录门户兜底（台账 v1.214）：gateway.account_mapping 账户映射种子。
 *
 * 用法（示例，落地一枚 local-v12 兜底管理员）：
 *   node scripts/seed-account-mapping.mjs --username admin --password '<口令>' \
 *     --roles ADMIN,EDITOR --principal admin-fallback --display '兜底管理员' \
 *     [--tenant local-v12] [--db agent_platform_u01_e2e]
 *
 * 口令哈希=PBKDF2WithHmacSHA256(120000 次/32 字节)，与网关 LocalAuthentication.verify 同参
 * （跨语言向量一致性由 LocalAuthenticationTest 锁定）。行不可删（迁移触发器），重复执行=更新
 * 凭据/角色（ON CONFLICT）。租户/库默认取 .env。
 */
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { execFileSync } from "node:child_process";

const REPO_ROOT = path.resolve(import.meta.dirname, "..");
const env = {};
for (const line of fs.readFileSync(path.join(REPO_ROOT, ".env"), "utf8").split(/\r?\n/)) {
  if (!line || line.startsWith("#")) continue;
  const i = line.indexOf("=");
  if (i > 0) env[line.slice(0, i)] = line.slice(i + 1).replace(/\r$/, "");
}
const arg = (name, fallback) => {
  const i = process.argv.indexOf("--" + name);
  return i > 0 ? process.argv[i + 1] : fallback;
};
const username = arg("username");
const password = arg("password");
const roles = arg("roles", "ADMIN,EDITOR");
const tenant = arg("tenant", env.AGENT_TENANT_ID || "local-v12");
const principal = arg("principal", username ? username + "-fallback" : "");
const display = arg("display", username || "");
const db = arg("db", (env.AGENT_DB_URL || "").split("/").pop()?.split("?")[0] || "agent_platform_dev_v12");
if (!username || !password) {
  console.error("用法：--username <账号> --password <口令> [--roles ADMIN,EDITOR] [--principal <主体>] [--display <显示名>] [--tenant local-v12] [--db <库名>]");
  process.exit(1);
}
const ITERATIONS = 120_000, KEY_BITS = 256;
const salt = crypto.randomBytes(16);
const dk = crypto.pbkdf2Sync(password, salt, ITERATIONS, KEY_BITS / 8, "sha256");
const sql = `insert into gateway.account_mapping(tenant_id,username,principal_id,display_name,roles,credential_salt,credential_hash,source,status)
values('${tenant}','${username}','${principal}','${display}','${roles}','${salt.toString("hex")}','${dk.toString("hex")}','LOCAL','ACTIVE')
on conflict (username) do update set tenant_id=excluded.tenant_id,principal_id=excluded.principal_id,
 display_name=excluded.display_name,roles=excluded.roles,credential_salt=excluded.credential_salt,
 credential_hash=excluded.credential_hash,source='LOCAL',status='ACTIVE',updated_at=now();`;
const PSQL = path.join(REPO_ROOT, ".tools", "postgresql-16.15", "pgsql", "bin", "psql.exe");
const run = execFileSync(PSQL, ["-h", "127.0.0.1", "-p", "25432", "-U", env.AGENT_DB_USER || "agent_v12", "-d", db, "-v", "ON_ERROR_STOP=1", "-c", sql], {
  env: { ...process.env, PGPASSWORD: env.AGENT_DB_PASSWORD, PGCLIENTENCODING: "GBK" },
  encoding: "utf8",
  stdio: ["ignore", "pipe", "pipe"],
});
console.log(`[seed] ${username} 映射已写入 ${db}.gateway.account_mapping（tenant=${tenant} principal=${principal} roles=${roles}）`);
