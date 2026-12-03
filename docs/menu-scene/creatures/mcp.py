# python -I mcp.py <tool> [json-args | @file.json]  -> печатает structuredContent, картинки кладёт в out/
import json, subprocess, sys, base64, os, time
sys.stdout.reconfigure(encoding='utf-8')
S = os.path.dirname(os.path.abspath(__file__))
JAR = os.path.join(S, 'run', 'Genomeia.jar')
JAVA = r'C:\Program Files\BellSoft\LibericaJDK-21\bin\java.exe'
tool = sys.argv[1]
arg = sys.argv[2] if len(sys.argv) > 2 else '{}'
if arg.startswith('@'):
    arg = open(arg[1:], encoding='utf-8').read()
args = json.loads(arg)
p = subprocess.Popen([JAVA, '-Duser.home=' + os.path.join(S, 'run', 'home'), '--enable-native-access=ALL-UNNAMED', '-jar', JAR, '--mcp'],
                     cwd=os.path.join(S, 'run'), stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
seq = 0


def rpc(method, params):
    global seq
    seq += 1
    p.stdin.write((json.dumps({'jsonrpc': '2.0', 'id': seq, 'method': method, 'params': params}) + '\n').encode('utf-8'))
    p.stdin.flush()
    while True:
        line = p.stdout.readline()
        if not line:
            raise SystemExit('server closed')
        m = json.loads(line)
        if m.get('id') == seq:
            return m


rpc('initialize', {'protocolVersion': '2025-11-25', 'capabilities': {}, 'clientInfo': {'name': 'claude-script', 'version': '1'}})
p.stdin.write(b'{"jsonrpc":"2.0","method":"notifications/initialized"}\n')
p.stdin.flush()
out = sys.stdout
if tool == 'tools/list':
    r = rpc('tools/list', {})
    for t in r['result']['tools']:
        print('##', t['name'], '\n', t.get('description', ''), '\n', json.dumps(t.get('inputSchema', {}), ensure_ascii=False))
else:
    r = rpc('tools/call', {'name': tool, 'arguments': args})
    if 'error' in r:
        print('RPC ERROR', json.dumps(r['error'], ensure_ascii=False))
        sys.exit(1)
    res = r['result']
    if res.get('isError'):
        print('TOOL ERROR')
    n = 0
    for c in res.get('content', []):
        if c.get('type') == 'image':
            n += 1
            fn = os.path.join(S, 'out', f'{tool}-{int(time.time())}-{n}.png')
            open(fn, 'wb').write(base64.b64decode(c['data']))
            print('IMAGE', fn)
    if 'structuredContent' in res:
        print(json.dumps(res['structuredContent'], ensure_ascii=False, indent=None))
    else:
        for c in res.get('content', []):
            if c.get('type') == 'text':
                print(c['text'])
p.stdin.close()
p.terminate()
