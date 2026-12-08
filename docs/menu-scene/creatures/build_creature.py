# Полный проход через MCP для gen/<имя>.layout.json + gen/<имя>.stages.json:
# макет → испытание → утверждение → геном → проверка → сохранение (старый файл генома убирается в genomes-old).
# python -I build_creature.py <имя> [ticks]
import json, os, subprocess, sys, shutil, time
sys.stdout.reconfigure(encoding='utf-8')
S = os.path.dirname(os.path.abspath(__file__))
PY = sys.executable
NAME = sys.argv[1]
TICKS = int(sys.argv[2]) if len(sys.argv) > 2 else 600


def call(tool, args):
    path = os.path.join(S, 'out', '_args.json')
    json.dump(args, open(path, 'w', encoding='utf-8'))
    r = subprocess.run([PY, '-I', os.path.join(S, 'mcp.py'), tool, '@' + path], capture_output=True, text=True, encoding='utf-8')
    lines = [l for l in r.stdout.splitlines() if l.strip()]
    imgs = [l[6:] for l in lines if l.startswith('IMAGE ')]
    body = [l for l in lines if not l.startswith('IMAGE ')]
    if any(l.startswith('TOOL ERROR') or l.startswith('RPC ERROR') for l in body) or (not body and not imgs):
        raise SystemExit(tool + ' failed: ' + '\n'.join(body)[:3000] + r.stderr[-1500:])
    return (json.loads(body[-1]) if body else {}), imgs


layout = json.load(open(os.path.join(S, 'gen', NAME + '.layout.json')))
lay, _ = call('create_body_layout', layout)
lid = lay['id']
trial, _ = call('test_body_layout', {'id': lid, 'ticks': TICKS})
print('trial', {k: trial.get(k) for k in ('survivedIntact', 'livingOriginalCells', 'remainingLinks', 'nonOverlappingLinksAfterTrial', 'lastQuarterEnergyChange')})
_, img = call('preview_body_layout', {'id': lid, 'view': 'settled', 'size': 1024})
print('layout preview', img)
call('approve_body_layout', {'id': lid, 'positionTolerance': 0.15})
stages = json.load(open(os.path.join(S, 'gen', NAME + '.stages.json')))
g, _ = call('create_genome', {'name': NAME, 'stages': stages, 'layoutId': lid})
did = g['id']
v, _ = call('validate_genome', {'id': did})
lc = v['layoutComparison']
print('valid', v['valid'], 'match', lc['matchesApprovedLayout'], 'maxErr', round(lc['maxPositionErrorWorldUnits'], 5),
      'world', v['worldGrowth']['outcome'], v['worldGrowth'].get('ticks'), 'cells', v['cells'])
if not v['valid']:
    print(json.dumps(v, ensure_ascii=False)[:3000])
    raise SystemExit(2)
_, img = call('preview_genome', {'id': did})
print('genome preview', img)
gfile = os.path.join(S, 'run', 'genomes', NAME + '.genome')
if os.path.exists(gfile):
    os.makedirs(os.path.join(S, 'run', 'genomes-old'), exist_ok=True)
    shutil.move(gfile, os.path.join(S, 'run', 'genomes-old', f'{NAME}-{int(time.time())}.genome'))
sv, _ = call('save_genome', {'id': did})
print('saved', sv)
