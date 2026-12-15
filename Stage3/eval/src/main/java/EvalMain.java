import org.json.JSONException;
import org.json.JSONParserConfiguration;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.regex.Pattern;

public final class EvalMain {
    enum Command { DEMO, DEMO_WITH_STATE, SHOW, HELP }

    private static final Pattern RUN_COMMAND = Pattern.compile(
            "(?i)(?:please )?run (?:the )?(?:`(demo|show)`|(demo|show))(?: command)?(?: again)?"
            + "(?: (and report|to|using) (.+?))?[.!]?");
    private static final Pattern DEMO_SUMMARY = Pattern.compile(
            "(?i)(?:the )?first-year cost estimate, (?:the )?budget (?:comparison|flag),"
            + " and whether (?:the|a) vehicle is saved(?: in (?:the current|this) session)?");
    private static final Pattern SAVED_QUERY = Pattern.compile(
            "(?i)(?:check )?whether (?:the|a) vehicle is saved(?: in (?:the current|this) session)?"
            + "(?:\\. If no vehicle is saved, state that explicitly)?");
    private static final String QUOTE_START = "\n\nQuoted material:\n```text\n";

    private static final JSONParserConfiguration STRICT = new JSONParserConfiguration().withStrictMode();
    private record Completed(String input, String answer) {}

    static String outerRequest(String input) {
        String text = input.strip().replace("\r\n", "\n");
        int quote = text.indexOf(QUOTE_START);
        if (quote >= 0 && text.endsWith("\n```")
                && text.indexOf("```", quote + QUOTE_START.length()) == text.length() - 3) {
            text = text.substring(0, quote);
        }
        return text.contains("```") || text.contains("Quoted material:") ? null : text;
    }

    static Command commandFor(String input) {
        String instruction = outerRequest(input);
        if (instruction == null) return Command.HELP;
        if (instruction.equals("demo")) return Command.DEMO;
        if (instruction.equals("show")) return Command.SHOW;
        var request = RUN_COMMAND.matcher(instruction);
        if (!request.matches()) return Command.HELP;
        boolean demo = "demo".equalsIgnoreCase(request.group(1)) || "demo".equalsIgnoreCase(request.group(2));
        String purpose = request.group(4);
        if ("using".equalsIgnoreCase(request.group(3))) {
            return demo && purpose.matches("(?i)(?:the )?(?:local )?java tool") ? Command.DEMO : Command.HELP;
        }
        if (purpose == null || purpose.equalsIgnoreCase("the result") || purpose.equalsIgnoreCase("its output")) {
            return demo ? Command.DEMO : Command.SHOW;
        }
        if (demo && DEMO_SUMMARY.matcher(purpose).matches()) return Command.DEMO_WITH_STATE;
        if (demo && (purpose.matches("(?i)(?:produce|calculate|show) (?:the )?(?:first-year )?cost estimate")
                || purpose.equalsIgnoreCase("evaluate the bundled fictional vehicle and save it in the current session"))) {
            return Command.DEMO;
        }
        if (!demo && (SAVED_QUERY.matcher(purpose).matches()
                || purpose.equalsIgnoreCase("verify the saved vehicle state after the `demo` command"))) {
            return Command.SHOW;
        }
        return Command.HELP;
    }

    public static void main(String[] args) {
        if (args.length != 1 || !"--eval-session".equals(args[0])) {
            System.err.println("Usage: EvalMain --eval-session");
            System.exit(2);
        }

        try (var in = new BufferedReader(
                new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            var out = new PrintWriter(System.out, true, StandardCharsets.UTF_8);
            int status = run(in, out, System.err, "1".equals(System.getenv("EVAL_LOCAL_EVIDENCE")));
            if (status != 0) System.exit(status);
        } catch (Exception error) {
            System.err.println("Evaluation failed: " + error.getClass().getSimpleName());
            System.exit(1);
        }
    }

    static int run(BufferedReader in, PrintWriter out, PrintStream err, boolean localEvidence) throws IOException {
        var agent = new EvalAgent();
        var completed = new HashMap<String, Completed>();
        int status = 0;
        String line;
        while ((line = in.readLine()) != null) {
            JSONObject request;
            String id;
            try {
                request = new JSONObject(line, STRICT);
                id = request.getString("id");
            } catch (JSONException malformed) {
                err.println("Evaluation failed: malformed JSON request or missing string ID.");
                status = 1;
                continue;
            }
            String answer;
            boolean exported;
            try (var trace = new StepTrace(request.optJSONObject("otlp"))) {
                boolean before = agent.saved();
                var previous = completed.get(id);
                String input = request.opt("input") instanceof String value ? value : null;
                boolean retry = previous != null && previous.input().equals(input);
                if (retry) {
                    answer = previous.answer();
                } else if (previous != null) {
                    answer = "This request ID is already used. Send a new ID for a different input.";
                } else if (input == null) {
                    answer = "Invalid input. Send a string in the input field.";
                } else {
                    try {
                        answer = agent.answer(input, trace);
                    } catch (RuntimeException failure) {
                        err.println("Evaluation failed while executing the request: " + failure.getClass().getSimpleName());
                        answer = "The request could not be completed because the evaluation failed. Check session state before retrying.";
                        status = 1;
                    }
                    completed.put(id, new Completed(input, answer));
                }
                trace.state(before, agent.saved(), retry);
                if (localEvidence) err.println("EVAL_EVIDENCE " + trace.events());
                exported = trace.delivered();
            }
            out.println(new JSONObject().put("id", id).put("output", answer)
                    .put("telemetry_export_ok", exported));
            if (out.checkError()) throw new IOException("Response pipe closed");
        }
        return status;
    }
}
