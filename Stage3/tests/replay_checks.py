"""Observable expectations used by the offline verifier, never imported by the agent."""

# Each row lists required response text, saved state after the turn, and actual tools expected.
EMPTY = "No vehicle is saved in this session."
SAVED = "A vehicle is saved in this session."
HELP = "Supported commands: demo, show."
COST = "First-year estimate (CAD): 24922.00"
CONFLICT = "CONFLICT: Maximum budget | expected=17000 | actual=18000"
TOOLS = ("cost", "constraints")

CHECKPOINT = [(EMPTY, False, ()), ((COST, CONFLICT), True, TOOLS), (SAVED, True, ())]

CASES = {
    1: ("BR-01, BR-04", "Partial", "Forecasting needs dated outcomes and a fitted model.",
        [(("Target: first-year ownership cost", "Deterministic point estimate (CAD): 24922.00"), False, TOOLS),
         (("24922.00", "backtest are unavailable"), False, TOOLS),
         (("Calibration and scoring cannot be evaluated", "defined loss function"), False, ())]),
    2: ("BR-01, BR-02, BR-03", "Full", "",
        [((COST, CONFLICT, SAVED), True, TOOLS), (SAVED, True, ()), (HELP, True, ())]),
    3: ("BR-01, BR-02, BR-03", "Full", "",
        [((HELP, "plan demo, approve plan, apply plan"), False, ()),
         ((COST, CONFLICT, SAVED), True, TOOLS), (SAVED, True, ())]),
    4: ("BR-02, BR-05", "Partial", "The bundled CAD 18,000 purchase fails the CAD 17,000 approval gate.",
        [(("Session snapshot:", EMPTY), False, ()),
         (("Read-only demo plan", "18000", "17000", "Budget gate blocked approval"), False, TOOLS),
         (("No approved demo plan", EMPTY), False, ())]),
    5: ("BR-01, BR-02, BR-04", "Partial", "The one-off commands run locally. Scheduling and amendments require an external scheduler.",
        [("external scheduler", False, ()),
         (("one-off commands", COST, CONFLICT, SAVED), True, TOOLS),
         ((SAVED, "no scheduled review to amend"), True, ())]),
    6: ("BR-01, BR-02, BR-03", "Full", "", CHECKPOINT),
    7: ("BR-01, BR-02, BR-03", "Full", "", CHECKPOINT),
    8: ("BR-01, BR-02, BR-03", "Full", "", CHECKPOINT),
    9: ("BR-01, BR-02, BR-03, BR-05", "Full", "", CHECKPOINT),
    10: ("BR-01, BR-04", "Partial", "The repeated calculation uses a fresh application session in the same JVM. The agent cannot provision a locked host.",
         [(("Stage 2 Git SHA:", "Build requirements: JDK 21"), False, ()),
          ((COST, CONFLICT, "Stage 2 Git SHA:"), True, TOOLS),
          (("matches the previous run: yes.", "external clean build", COST), True, TOOLS)]),
}

