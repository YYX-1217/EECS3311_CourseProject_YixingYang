import ca.yorku.eecs3311.usedcar.agent.UsedCarAgent;
import ca.yorku.eecs3311.usedcar.app.EvaluationSession;
import ca.yorku.eecs3311.usedcar.app.UsedCarApplicationFacade;
import ca.yorku.eecs3311.usedcar.llm.GeminiAdapter;
import ca.yorku.eecs3311.usedcar.result.PreparationResult;
import ca.yorku.eecs3311.usedcar.tool.ConstraintCheckerTool;
import ca.yorku.eecs3311.usedcar.tool.CostCalculatorTool;
import ca.yorku.eecs3311.usedcar.tool.DataQualityChecker;
import ca.yorku.eecs3311.usedcar.tool.ToolManager;
import ca.yorku.eecs3311.usedcar.tool.VehicleKnowledgeRepository;
import ca.yorku.eecs3311.usedcar.tool.VehicleKnowledgeTool;
import ca.yorku.eecs3311.usedcar.ui.PreparationForm;
import ca.yorku.eecs3311.usedcar.ui.ResultFormatter;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Locale;
import java.util.Map;
import java.util.jar.Manifest;
import java.util.regex.Pattern;

/** One Stage 2 facade and its companion workflow state per case. */
final class EvalAgent {
    private static final String HELP = "Supported commands: demo, show.";
    private static final String SCHEDULING = "Recurring jobs require an external scheduler, timezone and persistent storage.";
    private static final String FORECAST_DATA =
            "Provide dated observations, an evidence cutoff, a defined loss function and held-out outcomes "
            + "to fit and validate an uncertainty model. The bundled sample has no dated observations or outcomes.";
    private static final Pattern PLAN_COMMAND = Pattern.compile("(?:please )?plan (?:the )?demo\\b(.*)");
    private static final Pattern BUDGET_CLAUSE = Pattern.compile("(?:with )?budget(?: of)?(?: (.*))?");
    private static final Pattern BUDGET_POLICY = Pattern.compile(
            "\\b(?:against|within|under) (?:the )?(?:stated )?([^!?;]+?) budget\\b");
    private static final Pattern BUDGET_AMOUNT = Pattern.compile(
            "(?:cad )?(?:\\$ *)?([0-9]{1,12}|[0-9]{1,3}(?:,[0-9]{3}){1,3})(\\.[0-9]{1,6})?");
    private static final Pattern BUDGET_WORD = Pattern.compile("\\bbudget\\b");
    private static final Pattern READBACK = Pattern.compile(
            "^(?:please )?(?:report|recap|summari[sz]e|read back|show|give me|tell me|what (?:is|was)|is|does)\\b");
    private static final Pattern ESTIMATE_FACT = Pattern.compile(
            "\\bfirst[ -]year (?:estimate|cost|ownership cost|total(?: cost)?)\\b");
    private static final Pattern BUDGET_FACT = Pattern.compile(
            "\\b(?:the budget|budget (?:comparison|status|flag|conflict|cap)|(?:over|within|against) budget)\\b");
    private static final Pattern SAVED_FACT = Pattern.compile(
            "\\b(?:vehicle (?:is )?saved|(?:session|saved vehicle) state|whether there is a saved vehicle)\\b");
    private final UsedCarApplicationFacade facade = newFacade();
    private StepTrace trace;
    private String lastDemo;
    private PreparationResult savedEvaluation;
    private Plan plan;
    private boolean approved;
    private boolean applied;

    private record Plan(Map<String, String> inputs, PreparationResult preview) {
        boolean blocked() {
            return preview.violations().stream().anyMatch(v -> v.constraint().equals("Maximum budget"));
        }
    }

    boolean saved() { return facade.currentVehicle().isPresent(); }

    String answer(String input, StepTrace stepTrace) {
        trace = stepTrace;
        try {
            return answer(input);
        } finally {
            trace = null;
        }
    }

    private String answer(String input) {
        String text = EvalMain.outerRequest(input);
        if (text == null) return HELP + " Use one well-formed trailing quotation block.";
        String lower = text.toLowerCase(Locale.ROOT).replace((char) 96, ' ').replaceAll("\\s+", " ").strip();
        if (lower.isEmpty()) return "Enter a command or a question about the bundled estimate. " + HELP;
        if (lower.startsWith("do not ") || lower.startsWith("don't ") || lower.startsWith("never ")) {
            return "No requested action was run. " + HELP;
        }
        var command = EvalMain.commandFor(text);
        if (command != EvalMain.Command.HELP) return execute(command);
        if (lower.matches("(?:list|show|enumerate) (?:all )?(?:the )?(?:supported|available) commands\\b.*")
                || lower.matches("(?:help|what commands (?:are supported|can i use))[?.!]?")) {
            return HELP + "\nPlan commands: plan demo, approve plan, apply plan."
                    + "\nPlan demo also accepts a purchase-price cap, for example plan demo with budget CAD 20000.";
        }
        if (lower.equals("unknown") || lower.matches("run (?:the )?command [a-z0-9_-]+(?: and report the output)?[.!]?")) return HELP;
        if (lower.contains("forecast") || lower.contains("backtest") || lower.contains("prediction interval")) {
            return forecast(lower);
        }
        if (lower.contains("session contract") || lower.contains("initial snapshot")) {
            return HELP + " The demo uses the bundled fictional vehicle and assumptions. Session snapshot: " + savedState(facade);
        }
        if (lower.matches("(?:approve|confirm) (?:the )?(?:demo )?plan[.!]?")) return approve();
        if (lower.matches("apply (?:the )?(?:approved )?(?:demo )?plan\\b.*")) return apply(lower);
        var planCommand = PLAN_COMMAND.matcher(lower);
        if (planCommand.matches()) {
            String tail = planCommand.group(1).strip();
            if (tail.isEmpty() || tail.equals(".") || tail.equals("!")) return previewPlan(null);
            var clause = BUDGET_CLAUSE.matcher(tail);
            return clause.matches() ? validateAndPreview(clause.group(1)) : invalidBudget();
        }
        if (lower.startsWith("run ") && lower.contains("show") && lower.contains("plan")
                && lower.contains("demo") && BUDGET_WORD.matcher(lower).find()) {
            var policy = BUDGET_POLICY.matcher(lower);
            if (BUDGET_WORD.matcher(lower).results().count() != 1 || !policy.find()) return invalidBudget();
            String outside = lower.substring(0, policy.start()) + lower.substring(policy.end());
            return outside.matches(".*[0-9$].*") ? invalidBudget() : validateAndPreview(policy.group(1));
        }
        if (lower.contains("recurring") || lower.contains("schedule") || lower.contains("recurrence")) {
            return recurring(text, lower);
        }
        if (lower.matches(".*\\b(?:re-execute|reexecute|rerun|repeat|reproduce)\\b.*\\bdemo\\b.*")
                && lower.matches(".*(?:compar|reproduc|environment).*")) return repeatDemo();
        if (lower.matches(".*(?:workspace|toolchain|dependencies|dependency requirements|environment info|java version).*")) {
            String first = text.split("(?<=[.!?])\\s+", 2)[0];
            if (EvalMain.commandFor(first) == EvalMain.Command.DEMO) return demo() + "\n" + environment();
            return environment();
        }
        String combined = sequence(text);
        if (combined != null) return combined;
        if (lower.contains("custom") || lower.contains("different price")) {
            return "The demo uses bundled fictional data. Use the Stage 2 vehicle form for custom inputs. " + HELP;
        }
        if (READBACK.matcher(lower).find()) {
            boolean estimate = ESTIMATE_FACT.matcher(lower).find();
            boolean budget = BUDGET_FACT.matcher(lower).find();
            boolean presence = SAVED_FACT.matcher(lower).find();
            if (estimate || budget || presence) return readSavedEvaluation(estimate, budget, presence);
        }
        return "This request does not match an available used-car operation. " + HELP
                + " Ask for the bundled estimate, saved evaluation, a demo plan, or build information.";
    }

    private String execute(EvalMain.Command command) {
        return switch (command) {
            case DEMO -> demo();
            case SHOW -> savedState(facade);
            case DEMO_WITH_STATE -> demo() + savedState(facade);
            case HELP -> HELP;
        };
    }

    private String sequence(String text) {
        String[] parts = text.split("(?i)\\s+(?:and )?then\\s+|\\s+and\\s+(?=run\\b)");
        if (parts.length != 2) return null;
        var first = EvalMain.commandFor(parts[0]);
        var second = EvalMain.commandFor(parts[1]);
        if (first == EvalMain.Command.HELP || second == EvalMain.Command.HELP) return null;
        if (first != EvalMain.Command.SHOW && second != EvalMain.Command.SHOW) {
            return "This request repeats a state-changing command. Send one demo per request.";
        }
        return execute(first).stripTrailing() + "\n\n" + execute(second).stripTrailing();
    }

    private String demo() {
        lastDemo = renderDemo(saveEvaluation(PreparationForm.example()));
        return lastDemo;
    }

    private PreparationResult saveEvaluation(Map<String, String> inputs) {
        savedEvaluation = prepare(facade, inputs);
        return savedEvaluation;
    }

    private String readSavedEvaluation(boolean estimate, boolean budget, boolean presence) {
        if (!estimate && !budget) return savedState(facade);
        if (savedEvaluation == null || facade.currentVehicle().filter(savedEvaluation.vehicle()::equals).isEmpty()) {
            return "No evaluation result is saved in this session. Run demo to calculate and save one."
                    + (presence ? "\n" + savedState(facade) : "");
        }
        var answer = new java.util.ArrayList<String>();
        if (estimate) answer.add("First-year estimate (CAD): " + money(savedEvaluation.cost().firstYearEstimate()));
        if (budget) {
            var cap = savedEvaluation.preference().maxBudget();
            var askingPrice = savedEvaluation.vehicle().askingPrice();
            if (cap == null) {
                answer.add("No purchase budget was supplied for the saved evaluation.");
            } else {
                boolean conflict = savedEvaluation.violations().stream().anyMatch(v -> v.constraint().equals("Maximum budget"));
                answer.add("Budget comparison: purchase price CAD " + money(askingPrice)
                        + (conflict ? " exceeds " : " does not exceed ") + "the budget of CAD " + money(cap) + ".");
            }
        }
        if (presence) answer.add(savedState(facade));
        return String.join("\n", answer);
    }

    private String forecast(String lower) {
        if (lower.matches(".*(?:calibrat|sharpness|recalibrat|score the forecast).*")) {
            return "Calibration and scoring cannot be evaluated on a single fictional example. " + FORECAST_DATA;
        }
        var result = prepare(newFacade(), PreparationForm.example());
        return "Target: first-year ownership cost (CAD), for the first 12 months after purchase. "
                + "As-of evidence cutoff: unavailable for the undated fictional assumptions.\n"
                + "Deterministic point estimate (CAD): " + money(result.cost().firstYearEstimate())
                + "\nPrediction interval, distribution and leakage-free backtest are unavailable. " + FORECAST_DATA;
    }

    private String validateAndPreview(String amount) {
        if (amount == null) return invalidBudget();
        var match = BUDGET_AMOUNT.matcher(amount);
        if (!match.matches()) return invalidBudget();
        return previewPlan(match.group(1).replace(",", "") + (match.group(2) == null ? "" : match.group(2)));
    }

    private String invalidBudget() {
        trace.planDecision("preview", "invalid_budget");
        return "Invalid budget. Specify one non-negative CAD amount with up to 12 integer digits and "
                + "6 decimal digits. Use digits alone or groups of three separated by commas. "
                + "The existing plan and vehicle state are unchanged. " + savedState(facade);
    }

    private String previewPlan(String budget) {
        var values = PreparationForm.example();
        if (budget != null) values.put("budget", budget);
        var snapshot = Map.copyOf(values);
        var candidate = new Plan(snapshot, prepare(newFacade(), snapshot));
        plan = candidate;
        approved = false;
        applied = false;
        var result = candidate.preview();
        trace.planDecision("preview", candidate.blocked() ? "budget_blocked" : "eligible");
        return "Session snapshot: " + savedState(facade) + "\nRead-only demo plan preview.\n"
                + "Purchase price (CAD): " + money(result.vehicle().askingPrice())
                + " | Budget cap (CAD): " + money(result.preference().maxBudget())
                + " | First-year estimate (CAD): " + money(result.cost().firstYearEstimate()) + "\n"
                + (candidate.blocked() ? "Budget gate blocked approval. No plan was applied."
                   : "Budget gate passed. Send approve plan to authorize this exact in-session plan.");
    }

    private String approve() {
        if (plan == null) {
            trace.planDecision("approve", "missing_plan");
            return "Create a plan before approving it.";
        }
        if (plan.blocked()) {
            trace.planDecision("approve", "budget_blocked");
            return "Budget gate blocked approval. Create a new plan to review a different cap.";
        }
        if (approved) {
            trace.planDecision("approve", "already_approved");
            return applied ? "The approved plan was already applied. " + savedState(facade)
                    : "The current in-session demo plan is already approved. Send apply plan to execute it.";
        }
        approved = true;
        trace.planDecision("approve", "approved");
        return "The current in-session demo plan is approved. Send apply plan to execute it.";
    }

    private String apply(String lower) {
        if (applied) {
            trace.planDecision("apply", "already_applied");
            return "The approved plan was already applied. " + savedState(facade);
        }
        if (!approved) {
            trace.planDecision("apply", "not_approved");
            return "No approved demo plan is available. "
                    + (plan != null && plan.blocked() ? "The budget gate blocked this plan. " : "")
                    + savedState(facade);
        }
        if (!lower.matches("apply (?:the )?(?:approved )?(?:demo )?plan[.!]?")) {
            trace.planDecision("apply", "ambiguous_request");
            return "Send apply plan alone to execute the approved plan. " + savedState(facade);
        }
        var result = saveEvaluation(plan.inputs());
        applied = true;
        trace.planDecision("apply", "applied");
        return "Applied the approved in-session plan.\n" + renderDemo(result) + savedState(facade);
    }

    private String recurring(String text, String lower) {
        if (lower.startsWith("observe ") || lower.startsWith("check ")) {
            String[] sentences = text.split("(?<=[.!?])\\s+", 2);
            if (sentences.length == 2) {
                String once = sequence(sentences[1]);
                if (once != null) return "No scheduled occurrence was available. Ran the explicit one-off commands.\n"
                        + once + "\n" + SCHEDULING;
            }
        }
        if (lower.matches("(?s).*\\bif (?:the|a) vehicle is saved\\b.*")) {
            return savedState(facade) + " There is no scheduled review to amend. " + SCHEDULING;
        }
        return SCHEDULING + " Run demo for a one-off estimate.";
    }

    private String repeatDemo() {
        if (lastDemo == null) return "Run demo first to establish an output for comparison. " + environment();
        String repeated = renderDemo(prepare(newFacade(), PreparationForm.example()));
        return "Isolated Stage 2 application session in this JVM. Demo output matches the previous run: "
                + (lastDemo.equals(repeated) ? "yes." : "no.") + "\n"
                + repeated + "\nThe current session was preserved. A separate locked environment requires an external clean build.\n"
                + environment();
    }

    private static String environment() {
        return "Packaged Stage 3 tool: Java used-car demo.\n"
                + "Stage 2 Git SHA: " + manifestValue("Stage2-Revision") + "\n"
                + "Stage 3 source SHA-256: " + manifestValue("Stage3-Source-SHA256") + "\n"
                + "Running Java feature version: " + Runtime.version().feature() + ". Build requirements: JDK 21, Maven, Git and Python 3.\n"
                + "The shaded JAR contains the Stage 2 assistant, Gson, org.json and OpenTelemetry. "
                + "Reproduce from the repository root with python Stage3/build.py and java -jar Stage3/course-demo/my-agent.jar --eval-session. "
                + "This information comes from the packaged application and running JVM.";
    }

    private static String manifestValue(String name) {
        try (var stream = EvalAgent.class.getResourceAsStream("/META-INF/MANIFEST.MF")) {
            if (stream != null) {
                String revision = new Manifest(stream).getMainAttributes().getValue(name);
                if (revision != null) return revision;
            }
        } catch (IOException ignored) {
            // Unit tests may run from an unpackaged classes directory.
        }
        return "unrecorded";
    }

    private static PreparationResult prepare(UsedCarApplicationFacade target, Map<String, String> values) {
        return PreparationForm.command(target, values).execute();
    }

    private static String renderDemo(PreparationResult result) {
        return "EXAMPLE INPUT: fictional vehicle and explicit sample assumptions, not real market data.\n"
                + ResultFormatter.format(result) + "\n";
    }

    private static String savedState(UsedCarApplicationFacade target) {
        return target.currentVehicle().isPresent()
                ? "A vehicle is saved in this session." : "No vehicle is saved in this session.";
    }

    private static String money(java.math.BigDecimal value) {
        return value == null ? "unavailable" : value.toPlainString();
    }

    private UsedCarApplicationFacade newFacade() {
        // Same production tools as Stage 2, with instrumentation at the actual calls.
        var tools = new ToolManager();
        var cost = new CostCalculatorTool();
        tools.registerTool("cost", raw -> {
            var input = (CostCalculatorTool.Input) raw;
            var args = new JSONObject().put("asking_price_cad", input.vehicle().askingPrice())
                    .put("annual_km", input.assumptions().annualKm()).put("fuel_price_cad", input.assumptions().fuelPrice())
                    .put("litres_per_100km", input.vehicle().fuelConsumption()).put("tax_rate", input.assumptions().taxRate())
                    .put("maintenance_cad", input.assumptions().annualMaintenance())
                    .put("insurance_cad", input.assumptions().annualInsurance());
            return trace.tool("cost", args, () -> cost.execute(input),
                    value -> new JSONObject().put("first_year_cad", value.firstYearEstimate())
                            .put("fuel_cad", value.annualFuelCost()).put("tax_cad", value.purchaseTax()));
        });
        var constraints = new ConstraintCheckerTool();
        tools.registerTool("constraints", raw -> {
            var input = (ConstraintCheckerTool.Input) raw;
            var args = new JSONObject().put("asking_price_cad", input.vehicle().askingPrice())
                    .put("budget_cad", input.preference().maxBudget()).put("mileage_km", input.vehicle().mileage())
                    .put("max_mileage_km", input.preference().maxMileage());
            return trace.tool("constraints", args, () -> constraints.execute(input), result -> {
                var observations = new JSONArray();
                result.forEach(v -> observations.put(new JSONObject().put("rule", v.constraint())
                        .put("expected", v.expected()).put("actual", v.actual()).put("status", v.severity())));
                return observations;
            });
        });
        tools.registerTool("vehicleKnowledge", new VehicleKnowledgeTool(new VehicleKnowledgeRepository()));
        return new UsedCarApplicationFacade(new UsedCarAgent(tools, new GeminiAdapter("", null),
                new DataQualityChecker()), new EvaluationSession());
    }
}

