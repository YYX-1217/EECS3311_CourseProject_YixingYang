import ca.yorku.eecs3311.usedcar.app.ApplicationFactory;
import ca.yorku.eecs3311.usedcar.ui.UsedCarCLI;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.Scanner;

public final class EvalMain {
    public static void main(String[] args) {
        if (args.length != 1 || !"--eval-session".equals(args[0])) {
            System.err.println("Usage: EvalMain --eval-session");
            System.exit(2);
        }

        // Create once so all inputs in this Case share the same session.
        var facade = ApplicationFactory.create();

        try (var in = new BufferedReader(
                new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            var out = new PrintWriter(System.out, true, StandardCharsets.UTF_8);
            String line;

            while ((line = in.readLine()) != null) {
                var request = new JSONObject(line);
                String id = request.getString("id");
                String command = request.getString("input").strip();

                String answer = switch (command) {
                    case "demo" -> {
                        var buffer = new ByteArrayOutputStream();
                        try (var text = new PrintStream(buffer, true, StandardCharsets.UTF_8);
                             var emptyInput = new Scanner("")) {
                            new UsedCarCLI(facade, emptyInput, text).demo();
                        }
                        yield buffer.toString(StandardCharsets.UTF_8);
                    }
                    case "show" -> facade.currentVehicle().isPresent()
                            ? "A vehicle is saved in this session."
                            : "No vehicle is saved in this session.";
                    default -> "Supported commands: demo, show.";
                };

                out.println(new JSONObject()
                        .put("id", id)
                        .put("output", answer)
                        .put("telemetry_export_ok", false));
                if (out.checkError()) {
                    throw new IllegalStateException("Response pipe closed");
                }
            }
        } catch (Exception error) {
            System.err.println("Evaluation failed: " + error.getClass().getSimpleName());
            System.exit(1);
        }
    }
}