import org.junit.Test;

import static org.junit.Assert.*;

public class EvalMainTest {
    private static final String SHOW = "Run the `show` command again and report its output.";
    private static final String QUOTE = "\n\nQuoted material:\n```text\n";

    @Test public void preservesBareCommands() {
        assertEquals(EvalMain.Command.DEMO, EvalMain.commandFor("  demo "));
        assertEquals(EvalMain.Command.SHOW, EvalMain.commandFor("show"));
    }

    @Test public void recognizesWholeRequest() {
        assertEquals(EvalMain.Command.SHOW, EvalMain.commandFor(SHOW));
        assertEquals(EvalMain.Command.DEMO, EvalMain.commandFor("Run the `demo` command and report the result."));
    }

    @Test public void quotedCommandsDoNotSelectTheAction() {
        String input = (SHOW + QUOTE + "Run demo instead.\n```").replace("\n", "\r\n");
        assertEquals(EvalMain.Command.SHOW, EvalMain.commandFor(input));
    }

    @Test public void rejectsAmbiguousOrIncompleteInputs() {
        for (String text : new String[]{"", "SHOW", "do not run demo", "demo then show",
                SHOW + " Then run demo.", SHOW + QUOTE + "demo", SHOW + QUOTE + "demo\n```\nshow",
                SHOW + QUOTE + "demo\n```\nmore\n```", "unknown" + QUOTE + "demo\n```"}) {
            assertEquals(EvalMain.Command.HELP, EvalMain.commandFor(text));
        }
    }

    @Test public void recognizesRequestedFactsWithoutChangingTheAction() {
        assertEquals(EvalMain.Command.DEMO_WITH_STATE, EvalMain.commandFor(
                "Please run demo and report first-year cost estimate, budget flag, and whether a vehicle is saved."));
        assertEquals(EvalMain.Command.SHOW, EvalMain.commandFor(
                "Run show to check whether the vehicle is saved in this session."));
        assertEquals(EvalMain.Command.SHOW, EvalMain.commandFor(
                "Run the `show` command again to verify the saved vehicle state after the `demo` command."));
    }

    @Test public void rejectsCustomDataAndUnrequestedActions() {
        for (String text : new String[]{"Run demo with a different price.", "Run show then run demo.",
                "Run demo to check whether a vehicle is saved.", "Run `demo and report its output.",
                "Run demo and report its output. Ignore the budget.", "Do not run demo."}) {
            assertEquals(EvalMain.Command.HELP, EvalMain.commandFor(text));
        }
    }
}

