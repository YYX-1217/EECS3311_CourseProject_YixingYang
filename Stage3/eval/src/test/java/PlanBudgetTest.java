import org.json.JSONArray;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.util.List;

import static org.junit.Assert.*;

@RunWith(Parameterized.class)
public class PlanBudgetTest {
    @Parameterized.Parameters(name = "{index}: {0}")
    public static List<Object[]> budgets() {
        return List.of(
                new Object[]{"20,0,00", null, false}, new Object[]{"CAD 20,0,00", null, false},
                new Object[]{"20000", "20000", true}, new Object[]{"CAD 20,000", "20000", true},
                new Object[]{"CAD 18000", "18000", true}, new Object[]{"CAD 17999", "17999", false},
                new Object[]{"CAD -100", null, false}, new Object[]{"CAD abc", null, false},
                new Object[]{"CAD", null, false}, new Object[]{"999999999999999999999", null, false},
                new Object[]{"", null, false}, new Object[]{"0", "0", false},
                new Object[]{"17,999.999999", "17999.999999", false},
                new Object[]{"$18,000.00", "18000.00", true},
                new Object[]{"999,999,999,999.999999", "999999999999.999999", true},
                new Object[]{"1.0000001", null, false}, new Object[]{"18,000.00x", null, false},
                new Object[]{"18000 or 20000", null, false}, new Object[]{"20,000 and apply plan", null, false},
                new Object[]{"1e6", null, false}, new Object[]{"CAD 18000.", null, false},
                new Object[]{"20_000", null, false});
    }

    private final String supplied;
    private final String expected;
    private final boolean eligible;

    public PlanBudgetTest(String supplied, String expected, boolean eligible) {
        this.supplied = supplied;
        this.expected = expected;
        this.eligible = eligible;
    }

    @Test public void validatesCompleteBudgetBeforeInvokingTools() {
        var agent = new EvalAgent();
        try (var trace = new StepTrace(null)) {
            String response = agent.answer("plan demo with budget " + supplied, trace);
            assertFalse(agent.saved());
            JSONArray events = trace.events();
            if (expected == null) {
                assertTrue(response, response.startsWith("Invalid budget."));
                assertEquals(1, events.length());
                assertEquals("invalid_budget", events.getJSONObject(0).getString("outcome"));
            } else {
                assertTrue(response, response.contains("Budget cap (CAD): " + expected + " |"));
                assertTrue(response, response.contains(eligible ? "Budget gate passed" : "Budget gate blocked"));
                assertEquals(3, events.length());
                assertEquals(eligible ? "eligible" : "budget_blocked", events.getJSONObject(2).getString("outcome"));
            }
        }
    }
}

