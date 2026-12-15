"""Exercise the final executable JAR's budget validation and approval transaction."""
import argparse
import json
from pathlib import Path

from case_replay import JAR, verify_jar
from replay import observe, session

EXAMPLES = [
    ('20,0,00', None), ('CAD 20,0,00', None), ('20000', '20000'),
    ('CAD 20,000', '20000'), ('CAD 18000', '18000'), ('CAD 17999', '17999'),
    ('CAD -100', None), ('CAD abc', None), ('CAD', None), ('999999999999999999999', None),
    ('0', '0'), ('17,999.999999', '17999.999999'), ('$18,000.00', '18000.00'),
    ('CAD 18000 or 20000', None), ('CAD 18,000,0000', None),
]


def call(inputs):
    return observe(JAR, [dict(id=str(i), input=text) for i, text in enumerate(inputs, 1)], capture=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--previous-jar', type=Path, help='Optional earlier local JAR for the reproduced defect')
    args = parser.parse_args()
    identity = verify_jar(JAR)
    inputs = [f'plan demo with budget {text}' for text, _ in EXAMPLES]
    replies, evidence = call(inputs)
    preview = []
    for request, (value, cap), reply, events in zip(inputs, EXAMPLES, replies, evidence, strict=True):
        assert not events[-1]['saved_after']
        decisions = [e for e in events if e['kind'] == 'plan_decision']
        assert len(decisions) == 1
        if cap is None:
            assert reply.startswith('Invalid budget.') and len(events) == 2, (value, reply)
            assert decisions[0]['outcome'] == 'invalid_budget'
        else:
            assert f'Budget cap (CAD): {cap} |' in reply
            assert [e['name'] for e in events if e['kind'] == 'tool'] == ['cost', 'constraints']
        preview.append(dict(request=request, response=reply, events=events))
    sequence = ['plan demo with budget CAD 20,000', 'approve plan', inputs[0],
                'show', 'apply plan', 'apply plan']
    replies, evidence = call(sequence)
    assert 'is approved' in replies[1] and replies[2].startswith('Invalid budget.')
    assert replies[3] == 'No vehicle is saved in this session.'
    assert 'budget=20000 CAD' in replies[4] and evidence[4][-1]['saved_after']
    assert 'already applied' in replies[5] and not any(e['kind'] == 'tool' for e in evidence[5])
    if args.previous_jar:
        before = session(args.previous_jar, inputs[:1])[0]
        assert 'Budget cap (CAD): 17000 |' in before and not before.startswith('Invalid budget.')
    else:
        before = None
    payload = dict(**identity, checked=len(preview), reproduced_prior_response=before,
                   previews=preview, preservation_and_retry=[
                       dict(request=prompt, response=reply, events=events)
                       for prompt, reply, events in zip(sequence, replies, evidence, strict=True)])
    print(json.dumps(payload, indent=2))


if __name__ == '__main__':
    main()

