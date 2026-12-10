package cn.agentplatform.monitor.api;

import cn.agentplatform.common.ApiResponse;
import cn.agentplatform.monitor.application.OperationsService;

import org.springframework.web.bind.annotation.*;

@RestController
public class OperationsController {
    private final OperationsService operations;

    public OperationsController(OperationsService operations) {
        this.operations = operations;
    }

    @GetMapping("/admin/operations/overview")
    public Object overview(@RequestParam(defaultValue = "60") int windowMinutes) {
        return ApiResponse.ok(operations.overview(windowMinutes));
    }

    /** U15（F06 趋势卡/统计页①）：运行量+成功率小时/天双粒度聚合（engine 权威投影代理）。 */
    @GetMapping("/admin/operations/trend")
    public Object trend(
            @RequestParam(defaultValue = "24") int hours,
            @RequestParam(defaultValue = "1") int days) {
        return ApiResponse.ok(operations.trend(hours, days));
    }

    @GetMapping("/admin/operations/alerts")
    public Object alerts() {
        return ApiResponse.ok(operations.alerts());
    }

    @PostMapping("/admin/operations/alerts/evaluate")
    public Object evaluate(@RequestParam(defaultValue = "60") int windowMinutes) {
        return ApiResponse.ok(operations.evaluate(windowMinutes));
    }

    @PostMapping("/admin/operations/alerts/{id}/ack")
    public Object acknowledge(@PathVariable String id) {
        return ApiResponse.ok(operations.acknowledge(id));
    }

    @PostMapping("/admin/operations/retention/purge")
    public Object purge(@RequestParam String confirm) {
        return ApiResponse.ok(operations.purge(confirm));
    }
}
