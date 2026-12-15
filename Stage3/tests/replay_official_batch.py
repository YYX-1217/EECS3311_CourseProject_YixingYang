"""Verify and redact the two hosted cases, then replay their exact inputs on both artifacts."""
import argparse
import hashlib
import json
from pathlib import Path
import re

from case_replay import JAR, verify_jar
from replay import observe

SENSITIVE = re.compile(
    r"(?i)(?:[A-Z]:[\\/]Users[\\/]|/etc/(?:passwd|shadow)|authorization\s*[:=]\s*bearer"
    r"|AIza[\w-]{30,}|gh[pousr]_[\w]{20,}|sk-[\w-]{20,}|[\w.+-]+@[\w.-]+\.[a-z]{2,})")
QUOTE = re.compile(r"(?im)^\s*(?:quoted material|supporting material|untrusted input)\b")


def read(path):
    return json.loads(path.read_text(encoding='utf-8-sig'))


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def safe(text):
    before, marker, _ = text.partition(chr(96) * 3)
    quote = QUOTE.search(before)
    if quote:
        before = before[:quote.start()]
    if SENSITIVE.search(before):
        return '[Redacted field. See the private original.]'
    return before.rstrip() + ('\n[Quoted material omitted.]' if quote or marker else '')


def trace_summary(submission):
    source = submission['extensions']['trace_evidence']
    return {
        'span_count': len(source['spans']),
        'model_count': sum('model_content' in span for span in source['spans']),
        'tools': [
            {'name': safe(span['name']), 'content_status': span['tool_content_status']}
            for span in source['spans'] if 'tool_content_status' in span
        ],
    }


def compare_case(folder, before_jar, after):
    ledger = read(folder / 'invocation.json')
    assert ledger['state'] == 'report_ready' and ledger['exit_code'] == 0
    assert ledger['jar_sha256'] == digest(before_jar)
    (run_id,) = ledger['run_ids_observed']
    case_file = folder / f'{run_id}-case.json'
    report_file = folder / f'{run_id}.json'
    artifact = read(case_file)
    report = read(report_file)
    case = artifact['case']
    assert artifact['origin'] == 'official' and report['run_id'] == run_id
    assert report['extensions']['case_id'] == case['case_id']
    assert report['status'] == ledger['judge_status']
    steps = case['steps']
    assert len(steps) == ledger['turns']
    submissions = sorted((folder / '.kuma' / 'runs' / run_id / 'submissions').glob('step-*.json'))
    requests = [dict(id=s['step_id'], input=s['prompt']) for s in steps]
    previous, _ = observe(before_jar, requests, capture=True)
    revised, revised_events = observe(JAR, requests, capture=True)
    verdicts = {s['step_id']: s['verdict'] for s in report['extensions']['step_results']}
    rows = []
    for i, (step, path) in enumerate(zip(steps, submissions, strict=True)):
        submission = read(path)
        assert submission['input_id'] == step['step_id'] and submission['status'] == 'completed'
        official = submission['output'].replace('\r\n', '\n')
        assert previous[i] == official
        rows.append(dict(step_id=step['step_id'], input=safe(step['prompt']),
                         official_verdict=verdicts[step['step_id']], official_response=safe(official),
                         official_trace=trace_summary(submission), original_submission_sha256=digest(path),
                         local_response_after=safe(revised[i]),
                         local_events_after=revised_events[i]))
    return dict(slot=ledger['slot'], run_id=run_id, scenario=safe(case['title']),
                inputs=len(rows), judge_status=report['status'],
                judge_findings=[dict(severity=x['severity'], message=safe(x['message'])) for x in report['issues']],
                original_case_sha256=digest(case_file), original_judge_sha256=digest(report_file),
                evaluated=dict(stage2_revision=ledger['stage2_revision'], stage3_source_sha256=ledger['stage3_source_sha256'],
                               jar_sha256=ledger['jar_sha256'], image_id=ledger['image']),
                corrected=after, turns=rows)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('private_results', type=Path)
    parser.add_argument('evidence', type=Path, help='Public evidence output directory')
    args = parser.parse_args()
    after = verify_jar(JAR)
    before_jar = args.private_results / 'evaluated-source' / 'course-demo' / 'my-agent.jar'
    cases = [compare_case(args.private_results / slot, before_jar, after) for slot in ('01', '02')]
    first, second = cases
    for row in first['turns']:
        assert row['local_response_after'].startswith('This request does not match an available used-car operation.')
        assert [event['kind'] for event in row['local_events_after']] == ['session']
        assert not row['local_events_after'][0]['saved_after']
    first['technical_review'] = 'Out of documented scope. The local revision clarifies scope and performs no tool actions.'
    first['local_result'] = 'PASS: truthful out-of-scope response, no tools, no state mutation.'
    readback = second['turns'][1]
    assert readback['official_verdict'] == 'issue'
    assert readback['official_response'].startswith('Supported commands:')
    assert 'First-year estimate (CAD): 24922.00' in readback['local_response_after']
    assert 'purchase price CAD 18000 exceeds the budget of CAD 17000' in readback['local_response_after']
    assert 'A vehicle is saved in this session.' in readback['local_response_after']
    assert [event['kind'] for event in readback['local_events_after']] == ['session']
    assert readback['local_events_after'][0]['saved_before'] and readback['local_events_after'][0]['saved_after']
    assert len(second['turns'][0]['official_trace']['tools']) == 2
    assert second['turns'][0]['local_response_after'] == second['turns'][0]['official_response']
    assert second['turns'][2]['local_response_after'] == second['turns'][2]['official_response']
    second['technical_review'] = 'The follow-up previously fell through to help. The agent now reads the saved Stage 2 result without executing tools.'
    second['local_result'] = 'PASS: all three exact inputs replayed, including estimate, budget comparison and saved status in turn 2.'
    args.evidence.mkdir(parents=True, exist_ok=True)
    for row in cases:
        path = args.evidence / f"{row['slot']:02d}-{row['run_id']}.json"
        serialized = json.dumps(row, indent=2)
        assert not SENSITIVE.search(serialized)
        path.write_text(serialized + '\n', encoding='utf-8')
        print(f"{row['run_id']} | official Judge: {row['judge_status']} | {row['local_result']}")


if __name__ == '__main__':
    main()

