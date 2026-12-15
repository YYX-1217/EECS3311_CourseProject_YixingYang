"""Verify local KUMA receiver observations and export only allowlisted evidence."""
import argparse
import json
from pathlib import Path

from replay_checks import CONFLICT, COST, EMPTY, HELP, SAVED, TOOLS


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('results', type=Path)
    args = parser.parse_args()
    submissions = sorted(args.results.glob('.kuma/runs/*/submissions/step-*.json'))
    assert len(submissions) == 4 and len({f.parents[1].name for f in submissions}) == 1
    turns = []
    for i, file in enumerate(submissions, 1):
        data = json.loads(file.read_text(encoding='utf-8'))
        assert data['input_id'] == f'step-{i}' and data['status'] == 'completed'
        markers = [EMPTY, (COST, CONFLICT), HELP, SAVED][i - 1]
        markers = (markers,) if isinstance(markers, str) else markers
        assert all(marker in data['output'] for marker in markers)
        evidence = data['extensions']['trace_evidence']
        assert len(evidence['spans']) == (3 if i == 2 else 1)
        tools = []
        for span in evidence['spans']:
            assert 'model_content' not in span
            if 'tool_content_status' not in span:
                continue
            assert span['tool_content_status'] == {'arguments': 'present', 'result': 'present'}
            attrs = span['attributes']
            name = attrs['gen_ai.tool.name']
            args_value = attrs['gen_ai.tool.call.arguments']
            result = attrs['gen_ai.tool.call.result']
            assert args_value['asking_price_cad'] == 18000
            if name == 'cost':
                assert result['first_year_cad'] == 24922
                tools.append(dict(name=name, asking_price_cad=args_value['asking_price_cad'],
                                  first_year_cad=result['first_year_cad']))
            elif name == 'constraints':
                assert args_value['budget_cad'] == 17000
                assert any(x['rule'] == 'Maximum budget' and x['status'] == 'CONFLICT' for x in result)
                tools.append(dict(name=name, budget_cad=args_value['budget_cad'],
                                  asking_price_cad=args_value['asking_price_cad'], budget_status='CONFLICT'))
            else:
                raise AssertionError('Unexpected tool captured')
        assert sorted(t['name'] for t in tools) == (sorted(TOOLS) if i == 2 else [])
        turns.append(dict(turn=i, span_count=len(evidence['spans']), model_span_count=0,
                          tools=tools, output_checked=True))
    print(json.dumps(dict(mode='Docker Preflight, local KUMA receiver', turns=turns), indent=2))


if __name__ == '__main__':
    main()

