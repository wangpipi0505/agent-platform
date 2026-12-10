package cn.agentplatform.monitor.api;

import cn.agentplatform.common.*;
import cn.agentplatform.monitor.application.StatisticsService;

import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
public class StatisticsController {
    private final StatisticsService statistics;
    private final cn.agentplatform.monitor.application.PortraitService portrait;

    public StatisticsController(
            StatisticsService statistics,
            cn.agentplatform.monitor.application.PortraitService portrait) {
        this.statistics = statistics;
        this.portrait = portrait;
    }

    @GetMapping("/admin/statistics")
    public Object query(
            @RequestParam Map<String, String> query,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int pageSize) {
        Actor.current().requireRole("ADMIN");
        StatisticsService.validatePage(page, pageSize);
        return ApiResponse.ok(
                StatisticsService.page(
                        statistics.query(statistics.filters(query, false)), page, pageSize));
    }

    /**
     * U15（统计页五组卡）：画像聚合——评测通过率（本库）+技能调用 TopN+模型按条目用量
     * （服务票据面只读投影，来源级容错）。运行量趋势见 /admin/operations/trend（前端复用）。
     * 权限在 PortraitService 判定（ADMIN/OPERATOR 统计只读）。
     */
    @GetMapping("/admin/statistics/portrait")
    public Object portrait(@RequestParam(defaultValue = "7") int days) {
        return ApiResponse.ok(portrait.portrait(days));
    }

    @PostMapping("/admin/statistics/rebuild")
    public Object rebuild(@RequestBody Map<String, Object> query) {
        return ApiResponse.ok(StatisticsService.page(statistics.rebuild(query), 1, 50));
    }

    @GetMapping("/admin/statistics/snapshots")
    public Object snapshots() {
        return ApiResponse.ok(statistics.snapshots());
    }

    @GetMapping("/admin/statistics/snapshots/{id}")
    public Object snapshot(
            @PathVariable String id,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int pageSize) {
        StatisticsService.validatePage(page, pageSize);
        return ApiResponse.ok(StatisticsService.page(statistics.snapshot(id), page, pageSize));
    }

    @GetMapping("/admin/statistics/runs/{id}")
    public Object drilldown(@PathVariable String id) {
        return ApiResponse.ok(statistics.drilldown(id));
    }
}
