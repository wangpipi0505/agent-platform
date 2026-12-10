<script setup lang="ts">
import { dictValue } from "../../shared/dict";

const mode = defineModel<"all" | "any">();
</script>

<template>
  <el-form-item label="角色匹配方式">
    <el-radio-group :model-value="mode ?? 'all'" @update:model-value="mode = $event === 'any' ? 'any' : 'all'">
      <el-radio value="all">{{ dictValue("guard.rolesMode", "all") }}</el-radio>
      <el-radio value="any">{{ dictValue("guard.rolesMode", "any") }}</el-radio>
    </el-radio-group>
  </el-form-item>
</template>
