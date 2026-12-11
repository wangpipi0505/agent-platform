// 仅用于本机演示模型。编号和 UTC 区间必须来自本轮请求，计算和审批由真实服务完成。
export function route(text, available) {
  try { text = JSON.parse(text).message ?? text; } catch { /* 普通文本 */ }
  const q = String(text).trim();
  const help = {reply:"请查询目标列表、规划任务列表或任务状态。计算或提交时请提供编号和起止 UTC 时间。"};
  let name, args;
  const detail = q.match(/^查询规划记录\s+([1-9]\d{0,18})$/);
  const status = q.match(/^查询任务状态\s+([\w-]+)$/);
  const calc = q.match(/^(计算站星窗口|计算可见窗口|计算观测|计算共同观测|提交规划)\s+(?:观测星|卫星)\s+([\d,]+)\s+(站|目标)\s+([\w-]+)\s+(\S+Z)\s+至\s+(\S+Z)$/);
  if (detail) { name = "sgv-detail"; args = {id:detail[1]}; } else if (status) {
    name = "sgv-status"; args = {taskId:status[1]};
  } else if (calc) {
    const [,op,ids,kind,id,startTime,endTime] = calc;
    const sats = ids.split(",").map(Number);
    if (!sats.every(n=>Number.isSafeInteger(n)&&n>0) || !(Date.parse(startTime)<Date.parse(endTime))) return help;
    const body = {startTime,endTime};
    if (op === "计算站星窗口" && kind === "站" && sats.length === 1) {
      name = "sgv-downlink";
      Object.assign(body,{satelliteIds:sats,stations:[{stationId:id}],links:[{satelliteId:sats[0],stationId:id}]});
    } else if (kind === "目标" && Number.isSafeInteger(+id) && +id>0) {
      name = ({"计算可见窗口":"sgv-window","计算共同观测":"sgv-joint","计算观测":"sgv-observe","提交规划":"sgv-submit"})[op];
      if (name === "sgv-joint") {
        if (new Set(sats).size < 2) return help;
        body.observationConstraints = [{satelliteIds:sats,minDurationSec:0}];
      } else if (sats.length !== 1) return help;
      Object.assign(body,{observerSatelliteIds:sats,targetIds:[+id]});
    }
    args = {body};
  } else if (/目标列表|目标目录/.test(q)) {
    name = "sgv-targets"; args = {body:{pageNumber:1,pageSize:10}};
  } else if (/规划任务列表/.test(q)) {
    name = "sgv-history"; args = {pageNumber:1,pageSize:10};
  }
  if (!name || !available.has(name)) return help;
  return {call:{id:"call_sgv_"+Date.now(),type:"function",function:{name,arguments:JSON.stringify(args)}}};
}

export function summary(name, result) {
  const d = result.structured;
  const error = "未取得有效的可见窗口服务回执，请核对参数、权限和任务状态。";
  if (result.status !== "SUCCEEDED" || !d) return error;
  const json = JSON.stringify;
  switch (name) {
    case "sgv-targets":
      if (Number.isSafeInteger(d.total) && Array.isArray(d.targets))
        return "目标目录共 "+d.total+" 条，本页 "+json(d.targets.map(({id,name})=>({id,name})));
      break;
    case "sgv-history":
      if (Number.isSafeInteger(d.total) && Array.isArray(d.records))
        return "规划记录共 "+d.total+" 条，本页 "+json(d.records.map(({id,taskId,status})=>({id,taskId,status})));
      break;
    case "sgv-submit":
      if (d.taskId) return "已提交。查询任务状态 "+d.taskId;
      break;
    case "sgv-detail":
      if (d.id && d.taskId && d.status) return "规划记录 "+d.id+"，任务 "+d.taskId+" "+d.status+" "+d.completedPairs+"/"+d.totalPairs;
      break;
    case "sgv-status":
      if (d.taskId && d.status) return "任务 "+d.taskId+" "+d.status+" "+d.completedPairs+"/"+d.totalPairs;
      break;
    case "sgv-downlink":
      if (Array.isArray(d.satelliteStationWindows)) return "站星窗口 "+json(d.satelliteStationWindows)+"，跳过 "+d.totalSkippedLinks+" 条链路。";
      break;
    case "sgv-window":
      if (!Array.isArray(d.payloadResults) || !d.payloadResults.length) return error;
      return d.payloadResults.map(({payloadType,best})=>{
        if (!best || !Number.isFinite(best.visibleDurationSec) || !Array.isArray(best.visibleSatellites)) return error;
        // 首尾跨度包含不可见的间隙，逐段读取卫星、载荷、目标下的业务回执。
        const arcs = best.visibleSatellites.flatMap(s=>s.payloadResults.flatMap(p=>
          p.targets.flatMap(t=>t.visibleArcs.map(({startTime,endTime,durationSeconds})=>({
            satelliteId:s.satelliteId,targetId:t.targetId,startTime,endTime,durationSeconds
          })))));
        return payloadType+" 可见窗口 "+best.visibleArcCount+" 段，累计可见 "+best.visibleDurationSec+
          " 秒，跳过 "+best.totalSkippedPairs+" 对。"+json(arcs);
      }).join("\n");
    case "sgv-joint":
    case "sgv-observe":
      if (Array.isArray(d.results)) return "观测结果 "+json(d.results.map(({targetId,observationTypeName,arcs})=>({
        targetId,observationTypeName,arcs:arcs.map(({startTime,endTime,durationSec})=>({startTime,endTime,durationSec}))
      })))+"，跳过 "+d.totalSkippedPairs+" 对。";
  }
  return error;
}
