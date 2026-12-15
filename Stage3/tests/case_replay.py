"""Replay verified case inputs locally and emit shareable execution evidence."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import sys
import textwrap
from zipfile import ZipFile

from replay import ROOT, observe, session
from replay_checks import CASES

JAR = ROOT / 'course-demo/my-agent.jar'
sys.path.insert(0, str(ROOT))
from build import source_fingerprint


def manifest(jar):
    with ZipFile(jar) as archive:
        entries = set(archive.namelist())
        body = archive.read('META-INF/MANIFEST.MF').decode('utf-8').replace('\r\n ', '')
    return entries, body


def sha(data):
    return hashlib.sha256(data).hexdigest()


def verify_jar(jar):
    entries, body = manifest(jar)
    assert 'Main-Class: EvalMain' in body
    for entry in ('EvalMain.class', 'org/json/JSONObject.class', 'example.properties',
                  'ca/yorku/eecs3311/usedcar/app/UsedCarApplicationFacade.class',
                  'com/google/gson/Gson.class',
                  'io/opentelemetry/exporter/otlp/http/trace/OtlpHttpSpanExporter.class'):
        assert entry in entries, f'Missing JAR entry {entry}'
    revision = re.search(r'^Stage2-Revision: ([0-9a-f]{40})\r?$', body, re.MULTILINE)
    if revision is None:
        raise SystemExit('Run Stage3/build.py to build the JAR with its GitHub Stage 2 revision.')
    fingerprint = re.search(r'^Stage3-Source-SHA256: ([0-9a-f]{64})\r?$', body, re.MULTILINE)
    if fingerprint is None or fingerprint.group(1) != source_fingerprint():
        raise SystemExit('The JAR is stale for these Stage 3 sources. Run Stage3/build.py.')
    return dict(stage2_revision=revision.group(1), stage3_source_sha256=fingerprint.group(1),
                jar_sha256=sha(jar.read_bytes()))


def replay(file, original_results, identity, previous_jar, jar):
    case = json.loads(file.read_text(encoding='utf-8'))
    public_steps = case['steps']
    inputs = [s['input'] for s in public_steps]
    if original_results:
        raw = (original_results / case['case_file']).read_bytes()
        assert sha(raw) == case['case_sha256'], 'Original Case hash mismatch'
        steps = json.loads(raw)['case']['steps']
        assert [s['step_id'] for s in steps] == [s['step_id'] for s in public_steps]
        inputs = [s['prompt'] for s in steps]
    number = int(file.name[:2])
    requirements, scope, limitation, expected = CASES[number]
    requests = [dict(id=p['step_id'], input=prompt) for p, prompt in zip(public_steps, inputs, strict=True)]
    outputs, diagnostics = observe(jar, requests, capture=True)
    prior = session(previous_jar, inputs) if previous_jar else [None] * len(inputs)
    turns = []
    saved_before = False
    for step, output, events, test, previous in zip(public_steps, outputs, diagnostics, expected, prior, strict=True):
        markers, saved_after, tools = test
        markers = (markers,) if isinstance(markers, str) else markers
        assert output.strip() and all(marker in output for marker in markers), (number, step['step_id'], output)
        if "Stage 2 Git SHA:" in output:
            assert identity['stage2_revision'] in output and identity['stage3_source_sha256'] in output
        state = events[-1]
        assert state == dict(kind='session', saved_before=saved_before, saved_after=saved_after,
                             replayed_request=False), (number, step['step_id'], state)
        observed = [e for e in events if e['kind'] == 'tool']
        assert tuple(t['name'] for t in observed) == tools, (number, step['step_id'], observed)
        if tools:
            assert float(observed[0]['result']['first_year_cad']) == 24922
            assert observed[1]['result'][0]['status'] == 'CONFLICT'
        turns.append(dict(step_id=step['step_id'], user_input=step['input'],
                          historical_reply=step['output'], previous_local_reply=previous,
                          response=output, observable_state=state, tools=observed,
                          plan_decisions=[e for e in events if e['kind'] == 'plan_decision'], checks='PASS'))
        saved_before = saved_after
    return dict(case=number, run_id=case['run_id'], **identity,
                title=case['title'], requirements=requirements,
                historical_judge=case['status'], historical_findings=case['issues'],
                local_checks='PASS', coverage=scope, limitation=limitation, turns=turns)


def display(case, selected_turn):
    def paragraph(label, value):
        print(label)
        for line in value.splitlines():
            print(textwrap.fill(line, width=88, initial_indent='  ', subsequent_indent='  ', replace_whitespace=False))
        print()

    print("\nEECS3311 Stage 3  |  Case {:02d}  |  Local Retest".format(case['case']))
    print("=" * 88)
    paragraph('Scenario', case['title'])
    print("Original run ID  " + case['run_id'])
    print("Stage 2 Git SHA  " + case['stage2_revision'])
    print("Stage 3 source   " + case['stage3_source_sha256'])
    print("Requirements     " + case['requirements'])
    print("Actual turns     " + str(len(case['turns'])))
    print("Historical KUMA  " + case['historical_judge'])
    print()
    for i, turn in enumerate(case['turns'], 1):
        if selected_turn and i != selected_turn:
            continue
        print(f"TURN {i} / {len(case['turns'])}  [{turn['step_id']}]")
        print("-" * 88)
        prompt = turn['user_input'].split('\n\nQuoted material:', 1)
        paragraph('User input', prompt[0] + ('\n[Quoted material omitted from terminal display.]' if len(prompt) == 2 else ''))
        paragraph('Historical response', turn['historical_reply'])
        paragraph('Actual local response', turn['response'])
        state = turn['observable_state']
        print(f"Saved vehicle    {state['saved_before']} -> {state['saved_after']}")
        print("Executed tools   " + (", ".join(t['name'] for t in turn['tools']) or "none"))
        for decision in turn['plan_decisions']:
            print(f"Plan decision    {decision['action']} / {decision['outcome']}")
        print("Turn checks      " + turn['checks'])
        print()
    print("Local verification  PASS (responses, request IDs, tool calls and session state)")
    print("Behavior coverage   " + case['coverage'])
    if case['limitation']:
        paragraph('Remaining scope', case['limitation'])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--jar', type=Path, default=JAR)
    parser.add_argument('--previous-jar', type=Path, help='Optional earlier local build for side-by-side execution')
    parser.add_argument('--original-results', type=Path, help='Private directory containing original case files')
    parser.add_argument('--case', type=int, choices=range(1, 11))
    parser.add_argument('--turn', type=int, choices=range(1, 4))
    parser.add_argument('--display', action='store_true')
    parser.add_argument('--identity', action='store_true', help='Verify current JAR and print artifact identity')
    args = parser.parse_args()
    if args.turn and not args.case:
        parser.error('--turn requires --case')
    identity = verify_jar(args.jar)
    if args.identity:
        if args.jar.read_bytes() != (ROOT / 'eval/target/my-agent.jar').read_bytes():
            raise SystemExit('The target and deployment JARs differ. Run Stage3/build.py.')
        print(json.dumps(identity))
        return
    files = sorted((ROOT / 'evidence/official').glob('??-run_*.json'))
    assert [int(p.name[:2]) for p in files] == list(CASES)
    chosen = files[args.case-1:args.case] if args.case else files
    result = [replay(f, args.original_results, identity, args.previous_jar, args.jar) for f in chosen]
    if args.display:
        for case in result:
            display(case, args.turn)
    else:
        print(json.dumps(dict(check='local replay', original_files=bool(args.original_results),
                              **identity,
                              cases=result), indent=2))


if __name__ == '__main__':
    main()

