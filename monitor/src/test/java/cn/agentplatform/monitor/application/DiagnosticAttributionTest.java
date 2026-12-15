package cn.agentplatform.monitor.application;

import cn.agentplatform.common.Json;
import cn.agentplatform.common.diagnostics.DiagnosticAttribution;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.util.List;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;

class DiagnosticAttributionTest {
    @TestFactory
    Stream<DynamicTest> bothDiagnosticSourcesUseTheSameContractGoldens() throws IOException {
        JsonNode fixtures = fixtures();
        return StreamSupport.stream(fixtures.path("scenarios").spliterator(), false)
                .flatMap(scenario -> Stream.of("standalone", "platform").map(source ->
                        DynamicTest.dynamicTest(source + "/" + scenario.path("name").asText(), () -> {
                            var report = goldenReport(fixtures, scenario);
                            report.put("source", source);
                            if ("platform".equals(source)) report.withObject("/app").put("releaseId", "published-v3");
                            var diagnosis = DiagnosticAttribution.analyze(report);
                            var top = diagnosis.top1();
                            assertThat(diagnosis.rulesVersion()).isEqualTo("1.0.0");
                            assertThat(top.code()).isEqualTo(scenario.path("expectedTop1").textValue());
                            assertThat(diagnosis.candidates()).containsExactly(top);
                            assertThat(top.confidence()).isBetween(0.0, 1.0);
                            assertThat(top.suggestions()).isNotEmpty();
                            assertThat(top.evidence()).isNotEmpty().allSatisfy(evidence -> {
                                var located = report.at(evidence.path());
                                if (located.isIntegralNumber()) {
                                    assertThat(evidence.value()).isEqualTo(located.longValue());
                                } else {
                                    assertThat(evidence.value()).isEqualTo(located.textValue());
                                }
                            });
                        })));
    }

    @Test
    void observedComponentAndStatusCanSupplyEvidenceAndAreRankedAfterExactPrimaryCode() {
        var report = DiagnosticPackageImportTest.report();
        var error = (ObjectNode) report.path("error");
        error.putArray("chain").addObject().put("code", "TOOL_HTTP_FAILED")
                .putObject("location").put("toolCode", "lookup").put("httpStatus", 404);
        var diagnosis = DiagnosticAttribution.analyze(report);
        assertThat(diagnosis.candidates()).extracting(DiagnosticAttribution.Candidate::code)
                .containsExactly("AUTH_CREDENTIAL_INVALID", "ENV_TOOL_NOT_FOUND");
        assertThat(diagnosis.candidates().get(1).evidence()).contains(
                new DiagnosticAttribution.Evidence("/error/chain/0/location/httpStatus", 404L));
    }

    @Test
    void lacksEnoughEvidenceWhenOnlyUnstructuredTextSuggestsAFault() {
        var report = DiagnosticPackageImportTest.report();
        report.putObject("error").put("code", "TOOL_HTTP_FAILED").put("category", "ENV")
                .put("message", "401 404 timeout");
        report.putArray("tools").addObject().put("toolCode", "lookup").put("durationMs", 300000);
        assertThat(DiagnosticAttribution.analyze(report).top1()).isNull();
        assertThat(DiagnosticAttribution.analyze(report).candidates()).isEmpty();
    }

    @Test
    void evidenceOmitsUntrustedMessagesAndImproperFieldPointers() {
        var report = DiagnosticPackageImportTest.report();
        report.putObject("error").put("code", "TOOL_OUTPUT_SCHEMA_INVALID").put("category", "CONTRACT")
                .put("message", "customer body marker").putObject("location")
                .put("fieldPath", "Authorization: a synthetic private token").put("toolCode", "lookup");
        var top = DiagnosticAttribution.analyze(report).top1();
        assertThat(top.evidence()).extracting(DiagnosticAttribution.Evidence::path)
                .containsExactlyElementsOf(List.of("/error/code", "/error/location/toolCode"));
    }

    static JsonNode fixtures() throws IOException {
        try (var input = DiagnosticAttributionTest.class.getResourceAsStream("/agent-diagnostics/fault-fixtures.json")) {
            if (input == null) throw new IOException("Missing diagnostic fault fixtures");
            return Json.mapper().readTree(input);
        }
    }

    static ObjectNode goldenReport(JsonNode fixtures, JsonNode scenario) {
        var report = (ObjectNode) fixtures.path("reportBase").deepCopy();
        report.set("error", scenario.path("error"));
        return report;
    }
}
