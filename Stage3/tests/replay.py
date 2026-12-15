"""Replay the public Case 08 evidence against a locally built evaluation JAR."""
import argparse
import json
import os
from pathlib import Path
import subprocess

ROOT = Path(__file__).resolve().parents[1]


def observe(jar, requests, *, capture=False):
    data = ''.join(json.dumps(request) + '\n' for request in requests)
    env = {key: value for key, value in os.environ.items()
           if key not in {'GEMINI_API_KEY', 'GEMINI_MODEL', 'EVAL_LOCAL_EVIDENCE'}}
    if capture:
        env['EVAL_LOCAL_EVIDENCE'] = '1'
    result = subprocess.run(['java', '-jar', str(jar), '--eval-session'], input=data,
                            encoding='utf-8', capture_output=True, check=True, timeout=30, env=env)
    replies = [json.loads(line) for line in result.stdout.splitlines()]
    events = []
    for line in result.stderr.splitlines():
        assert capture and line.startswith('EVAL_EVIDENCE '), line
        events.append(json.loads(line.removeprefix('EVAL_EVIDENCE ')))
    assert [r['id'] for r in replies] == [r['id'] for r in requests]
    assert all(r['telemetry_export_ok'] is False for r in replies)
    assert len(events) == (len(requests) if capture else 0)
    return [r['output'].replace('\r\n', '\n') for r in replies], events


def session(jar, inputs):
    requests = [dict(id=str(i), input=text) for i, text in enumerate(inputs, 1)]
    return observe(jar, requests)[0]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--jar', type=Path, default=ROOT / 'course-demo/my-agent.jar')
    parser.add_argument('--baseline', action='store_true')
    args = parser.parse_args()
    case = json.loads(next((ROOT / 'evidence/official').glob('08-run_*.json')).read_text(encoding='utf-8'))
    case_outputs = session(args.jar, [s['input'] for s in case['steps']])
    empty, demo, help_text, saved_state = session(args.jar, ['show','demo','unknown','show'])
    assert empty == 'No vehicle is saved in this session.'
    assert 'First-year estimate (CAD): 24922.00' in demo
    assert help_text == 'Supported commands: demo, show.'
    assert saved_state == 'A vehicle is saved in this session.'
    assert session(args.jar, ['show']) == [empty]
    if args.baseline:
        baseline = json.loads((ROOT / 'evidence/local/before.json').read_text(encoding='utf-8'))
        assert case_outputs == [t['response']['output'] for t in baseline['turns']]
        assert 'CONFLICT: Maximum budget | limit=17000 | actual=18000' in demo
    else:
        assert case_outputs == [empty, demo, saved_state]
        assert 'CONFLICT: Maximum budget | expected=17000 | actual=18000' in demo
        summary = ('Please run demo and report first-year cost estimate, budget flag, '
                   'and whether a vehicle is saved in this session.')
        probe = 'Run show to check whether a vehicle is saved.'
        results = session(args.jar, [probe, 'Run demo with a custom vehicle.', probe,
                                     summary, 'Run demo then run demo.', probe])
        assert results[0] == results[2] == empty
        assert results[1].startswith('The demo uses bundled fictional data.')
        assert results[3:] == [demo + saved_state,
                               'This request repeats a state-changing command. Send one demo per request.',
                               saved_state]
    bad = subprocess.run(['java','-jar',str(args.jar),'--eval-session'],input='{\n',
                         encoding='utf-8',capture_output=True,timeout=30)
    assert bad.returncode == 1 and not bad.stdout and 'Evaluation failed:' in bad.stderr
    print('PASS: Case 08 replay, four-command session, fresh state, stderr error path.')


if __name__ == '__main__':
    main()

