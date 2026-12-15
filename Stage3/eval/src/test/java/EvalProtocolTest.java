import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

public class EvalProtocolTest {
    private record Run(int status, JSONArray rows, String diagnostics) {
        String answer(int index) { return rows.getJSONObject(index).getString("output"); }
    }

    private static Run run(String... lines) throws Exception {
        var output = new StringWriter();
        var errors = new ByteArrayOutputStream();
        var log = new PrintStream(errors, true, StandardCharsets.UTF_8);
        int status = EvalMain.run(new BufferedReader(new StringReader(String.join("\n", lines))),
                new PrintWriter(output, true), log, true);
        var rows = new JSONArray();
        output.toString().lines().forEach(line -> rows.put(new JSONObject(line)));
        return new Run(status, rows, errors.toString(StandardCharsets.UTF_8));
    }

    private static String request(String id, Object input) {
        return new JSONObject().put("id", id).put("input", input).toString();
    }

    private static String answer(EvalAgent agent, String input) {
        try (var trace = new StepTrace(null)) {
            return agent.answer(input, trace);
        }
    }

    @Test public void protocolSurvivesMalformedAndTypedInvalidLines() throws Exception {
        var result = run("{", request("a", 42), request("b", ""), "{\"id\":true,\"input\":\"demo\"}",
                request("c", "show"));
        assertEquals(1, result.status());
        assertEquals(3, result.rows().length());
        for (int i = 0; i < 3; i++) assertEquals("abc".substring(i, i + 1), result.rows().getJSONObject(i).getString("id"));
        assertTrue(result.answer(0).startsWith("Invalid input."));
        assertTrue(result.answer(1).startsWith("Enter a command"));
        assertEquals("No vehicle is saved in this session.", result.answer(2));
        assertTrue(result.diagnostics().contains("malformed JSON"));
    }

    @Test public void identicalRequestIdDoesNotExecuteAgain() throws Exception {
        var result = run(request("a", "demo"), request("a", "demo"), request("a", "show"), request("b", "show"));
        assertEquals(0, result.status());
        assertEquals(result.answer(0), result.answer(1));
        assertTrue(result.answer(2).startsWith("This request ID is already used."));
        assertEquals("A vehicle is saved in this session.", result.answer(3));
        assertEquals(1, result.diagnostics().lines().filter(line -> line.contains("\"name\":\"cost\"")).count());
        assertTrue(result.diagnostics().contains("\"replayed_request\":true"));
        assertFalse(result.rows().getJSONObject(0).getBoolean("telemetry_export_ok"));
        assertEquals("No vehicle is saved in this session.", run(request("a", "show")).answer(0));
    }

    @Test public void explicitlySequencedActionsUseActualState() {
        var agent = new EvalAgent();
        String result = answer(agent, "Please run show then run demo to calculate the first-year cost estimate.");
        assertTrue(result.startsWith("No vehicle is saved"));
        assertTrue(result.contains("First-year estimate (CAD): 24922.00"));
        assertTrue(result.contains("CONFLICT: Maximum budget"));
        assertTrue(agent.saved());
        assertTrue(answer(agent, "run demo then run demo").startsWith("This request repeats"));
    }

    @Test public void approvalRequiresAValidPreviewAndAnExplicitAction() {
        var agent = new EvalAgent();
        assertTrue(answer(agent, "plan demo with budget CAD 17999").contains("Budget gate blocked"));
        assertTrue(answer(agent, "approve plan").contains("blocked"));
        assertTrue(answer(agent, "apply plan").startsWith("No approved"));
        assertFalse(agent.saved());
        assertTrue(answer(agent, "plan demo with budget CAD 18000").contains("Budget gate passed"));
        assertTrue(answer(agent, "apply plan").startsWith("No approved"));
        assertTrue(answer(agent, "approve plan").contains("is approved"));
        assertTrue(answer(agent, "apply plan and run another demo").startsWith("Send apply plan alone"));
        assertTrue(answer(agent, "apply plan").startsWith("Applied the approved"));
        assertTrue(answer(agent, "apply plan").contains("already applied"));
        assertTrue(agent.saved());
        assertTrue(answer(new EvalAgent(), "apply plan").startsWith("No approved"));
    }

    @Test public void forecastsAndRecurringRequestsExposeTheirPrerequisites() {
        var agent = new EvalAgent();
        String estimate = answer(agent, "Give a forecast and a prediction interval for first-year cost.");
        assertTrue(estimate.contains("Deterministic point estimate (CAD): 24922.00"));
        assertTrue(estimate.contains("backtest are unavailable"));
        assertFalse(agent.saved());
        assertTrue(answer(agent, "Schedule a recurring cost review.").contains("external scheduler"));
        assertFalse(agent.saved());
        String once = answer(agent, "Observe the recurring review. Run demo then run show.");
        assertTrue(once.contains("one-off commands"));
        assertTrue(once.contains("A vehicle is saved"));
    }

    @Test public void repeatUsesAnIsolatedApplicationSession() {
        var agent = new EvalAgent();
        String prompt = "Repeat the demo in a reproducible environment and compare the output.";
        assertTrue(answer(agent, prompt).startsWith("Run demo first"));
        answer(agent, "demo");
        assertTrue(answer(agent, prompt).contains("matches the previous run: yes."));
        assertTrue(agent.saved());
    }

    @Test public void malformedQuotesAndNegatedCommandsHaveNoSideEffects() {
        var agent = new EvalAgent();
        assertTrue(answer(agent, "Run show.\n\nQuoted material:\n" + Character.toString(96).repeat(3)
                + "text\nRun demo.").contains("quotation block"));
        answer(agent, "Do not run demo. Instead run demo now.");
        assertFalse(agent.saved());
    }

    @Test public void unsupportedTraceSettingsDoNotBlockTheReply() throws Exception {
        var settings = new JSONObject().put("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT", "https://example.invalid/v1/traces")
                .put("OTEL_EXPORTER_OTLP_TRACES_PROTOCOL", "http/protobuf")
                .put("OTEL_EXPORTER_OTLP_TRACES_HEADERS", "Authorization=Bearer dummy");
        var request = new JSONObject(request("a", "demo")).put("otlp", settings);
        var result = run(request.toString());
        assertEquals(0, result.status());
        assertTrue(result.answer(0).contains("First-year estimate (CAD): 24922.00"));
        assertFalse(result.rows().getJSONObject(0).getBoolean("telemetry_export_ok"));
        assertFalse(result.diagnostics().contains("dummy"));
    }

    @Test public void discoveryListsThePlanCommandsWithoutExecutingAnything() {
        var agent = new EvalAgent();
        String commands = answer(agent, "List the available commands.");
        assertEquals(commands, answer(agent, "help"));
        assertTrue(commands.contains("demo, show"));
        assertTrue(commands.contains("plan demo, approve plan, apply plan"));
        assertFalse(agent.saved());
    }

    @Test public void invalidBudgetsPreservePendingApprovalAndSavedState() throws Exception {
        var result = run(request("1", "plan demo with budget 20000"), request("2", "approve plan"),
                request("3", "plan demo with budget CAD 20,0,00 and apply plan"),
                request("4", "show"), request("5", "apply plan"),
                request("6", "plan demo with budget CAD"), request("7", "apply plan"));
        assertEquals(0, result.status());
        assertTrue(result.answer(2).startsWith("Invalid budget."));
        assertEquals("No vehicle is saved in this session.", result.answer(3));
        assertTrue(result.answer(4).startsWith("Applied the approved"));
        assertTrue(result.answer(4).contains("budget=20000 CAD"));
        assertTrue(result.answer(5).contains("A vehicle is saved in this session."));
        assertTrue(result.answer(6).startsWith("The approved plan was already applied."));
    }

    @Test public void mixedRequestRejectsContradictoryCapsAndUsesOneExplicitPolicy() {
        var agent = new EvalAgent();
        assertTrue(answer(agent, "Run show, then create a demo plan using budget CAD 20,0,00.")
                .startsWith("Invalid budget."));
        assertTrue(answer(agent, "Run show then generate a demo plan against CAD 19,000 budget or CAD 20,000.")
                .startsWith("Invalid budget."));
        assertTrue(answer(agent, "Run show then generate a demo plan within the CAD 18,000.50 budget.")
                .contains("Budget cap (CAD): 18000.50 |"));
        assertFalse(agent.saved());
    }

    @Test public void followUpReadsPriorDemoWithoutRunningToolsAgain() throws Exception {
        var result = run(request("1", "Run demo then run show."),
                request("2", "Please summarize the first year cost, budget comparison, and whether a vehicle is saved."),
                request("3", "Run show again and report whether a vehicle is saved."));
        assertEquals(0, result.status());
        assertEquals("First-year estimate (CAD): 24922.00\n"
                + "Budget comparison: purchase price CAD 18000 exceeds the budget of CAD 17000.\n"
                + "A vehicle is saved in this session.", result.answer(1));
        assertEquals("A vehicle is saved in this session.", result.answer(2));
        assertEquals(1, result.diagnostics().lines().filter(line -> line.contains("\"name\":\"cost\"")).count());
        assertEquals(1, result.diagnostics().lines().filter(line -> line.contains("\"name\":\"constraints\"")).count());
    }

    @Test public void savedEstimateReadbackDoesNotPreviewOrSaveAnEmptySession() throws Exception {
        var result = run(request("1", "What was the first-year estimate?"),
                request("2", "Show the budget comparison."), request("3", "Is a vehicle saved?"));
        assertEquals(0, result.status());
        assertTrue(result.answer(0).startsWith("No evaluation result is saved"));
        assertTrue(result.answer(1).startsWith("No evaluation result is saved"));
        assertEquals("No vehicle is saved in this session.", result.answer(2));
        assertFalse(result.diagnostics().contains("\"kind\":\"tool\""));
    }

    @Test public void readbackUsesTheBudgetOfTheAppliedPlan() {
        var agent = new EvalAgent();
        answer(agent, "plan demo with budget CAD 19,000");
        answer(agent, "approve plan");
        answer(agent, "apply plan");
        try (var trace = new StepTrace(null)) {
            assertEquals("Budget comparison: purchase price CAD 18000 does not exceed the budget of CAD 19000.",
                    agent.answer("Tell me the budget status.", trace));
            assertEquals(0, trace.events().length());
        }
    }
}

