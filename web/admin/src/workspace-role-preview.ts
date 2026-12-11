type Guard = { roles?: string[]; rolesMode?: string; attributes?: Record<string, unknown> };
type Skill = { status: string; guard?: Guard };
type Reference = { enabled?: boolean; profiles?: string[] };

function roleMatches(role: string, guard: Guard = {}) {
  const roles = guard.roles ?? [];
  if (!Array.isArray(roles) || ![undefined, "all", "any"].includes(guard.rolesMode)) return false;
  if (role === "ADMIN" || !roles.length) return true;
  return guard.rolesMode === "any" ? roles.includes(role) : roles.every(item => item === role);
}

// Mirrors RoleGuard.matches and RunSnapshotService's enabled/profile selection.
// A role alone supplies no data attributes and can never authorize an invocation.
export function roleImpact(role: string, granted: readonly string[], app: Guard, ref: Reference, skill: Skill | undefined, profile: string) {
  if (!granted.includes(role)) return "未授予此角色";
  if (!roleMatches(role, app)) return "应用角色不匹配";
  if (ref.enabled === false) return "草稿已关闭";
  if (profile && !ref.profiles?.includes(profile)) return "不在当前工具档案";
  if (!skill || !["PUBLISHED", "ARCHIVED"].includes(skill.status)) return "缺少可核验的技能版本";
  if (!roleMatches(role, skill.guard)) return "技能角色不匹配";
  if (Object.keys(app.attributes ?? {}).length || Object.keys(skill.guard?.attributes ?? {}).length) return "需核验账号数据范围";
  return "角色条件满足";
}
