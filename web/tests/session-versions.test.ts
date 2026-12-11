import { describe, expect, it } from 'vitest';
import { compareSessionVersion } from '../shared/session-versions';

describe('授权版本比对', () => {
  const fixed = {appCode:'app', versionNo:2, configReleaseId:'rel-a', configEnvironment:'test'};
  const live = {appCode:'app', versionNo:2};
  const xp = {appCode:'app', appVersion:2, configReleaseRef:{configReleaseId:'rel-b'}, integrationProfileRef:{environment:'test'}};
  it('同应用线上更新或回退都提示创建新会话', () => {
    expect(compareSessionVersion(fixed, {...live, versionNo:3})).toBe(true);
    expect(compareSessionVersion(fixed, {...live, versionNo:1})).toBe(true);
    expect(fixed.versionNo).toBe(2);
  });
  it('缺失、跨应用或未核实的版本保持未知', () => {
    for (const reply of [null, {...live,appCode:'other',versionNo:3}, {...live, versionNo:'3'}, {...live,versionNo:0}])
      expect(compareSessionVersion(fixed, reply)).toBe(false);
  });
  it('只比较同环境同应用同线上版本的核验配置', () => {
    expect(compareSessionVersion(fixed, live, xp)).toBe(true);
    expect(compareSessionVersion(fixed, live, {...xp, appVersion:1})).toBe(false);
    expect(compareSessionVersion(fixed, live, {...xp, integrationProfileRef:{environment:'dev'}})).toBe(false);
    expect(compareSessionVersion({...fixed, configEnvironment:undefined},live,xp)).toBe(false);
    expect(compareSessionVersion(fixed, live)).toBe(false);
  });
});
