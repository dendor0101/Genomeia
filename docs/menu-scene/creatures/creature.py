# Конструктор существ для MCP игры: клетки в локальных координатах → макет (layout) и стадии роста.
# Связь = всякое перекрытие дисков (инвариант редактора); растут только от крупных клеток (0.5).
import json, math, os, sys
sys.stdout.reconfigure(encoding="utf-8")

DS = 0.75          # шаг решётки
DN = 0.65          # шаг между рядами
DIRECTED = {'tail', 'eye', 'motor_neuron', 'excreta', 'speed_sensor', 'pheromone_emitter'}


def abgr(rgb):
    r, g, b = (rgb >> 16) & 255, (rgb >> 8) & 255, rgb & 255
    v = (255 << 24) | (b << 16) | (g << 8) | r
    return v - (1 << 32) if v >= (1 << 31) else v


def wrap(a):
    while a > math.pi: a -= 2 * math.pi
    while a < -math.pi: a += 2 * math.pi
    return a


class Body:
    def __init__(self, name):
        self.name = name
        self.cells = []
        self.neural = []      # (источник, получатель)

    def add(self, x, y, r=0.5, type='leaf', color=0x6f8f2f, **kw):
        c = dict(x=x, y=y, r=r, type=type, color=color)
        c.update(kw)
        self.cells.append(c)
        return len(self.cells) - 1

    def fill(self, inside, x0, x1, y0, y1, **kw):
        """Шестиугольная решётка дисков 0.5 внутри inside(x, y)."""
        ids = []
        j = 0
        y = y0
        while y <= y1 + 1e-9:
            off = DS / 2 if j % 2 else 0.0
            x = x0 + off
            while x <= x1 + 1e-9:
                if inside(x, y):
                    ids.append(self.add(x, y, **kw))
                x += DS
            y += DN
            j += 1
        return ids

    def rings(self, shape, depth_step=0.7, along=0.72, min_r=0.3, **kw):
        """«Луковица»: вложенные кольца клеток 0.5 по контуру shape(t, d) → (x, y) — точка контура
        с отступом d внутрь по параметру t∈[0,1). Клетки на кольце — равномерно по длине дуги, кольца
        — через depth_step: край тела гладкий, треугольники сетки почти правильные (без игл и
        складок, которые даёт край шестиугольной решётки). Возвращает номера по кольцам."""
        out = []
        d = 0.0
        while True:
            pts = [shape(k / 400.0, d) for k in range(400)]
            seg = [math.hypot(pts[(k + 1) % 400][0] - pts[k][0], pts[(k + 1) % 400][1] - pts[k][1]) for k in range(400)]
            L = sum(seg)
            if L < 2 * math.pi * min_r:
                break
            n = max(3, int(round(L / along)))
            # равномерно по длине дуги, кольца сдвинуты на полшага друг к другу
            ring, acc, k, target = [], 0.0, 0, (len(out) % 2) * 0.5 * L / n
            want = [target + i * L / n for i in range(n)]
            wi = 0
            for k in range(400):
                while wi < n and acc + seg[k] >= want[wi]:
                    f = (want[wi] - acc) / seg[k] if seg[k] > 0 else 0.0
                    p, q = pts[k], pts[(k + 1) % 400]
                    ring.append(self.add(p[0] + (q[0] - p[0]) * f, p[1] + (q[1] - p[1]) * f, **kw))
                    wi += 1
                acc += seg[k]
            # кольцо сплющилось (противоположные стороны ближе 0.62) — убрать его и закончить
            flat = any(math.hypot(self.cells[ring[i]]['x'] - self.cells[ring[j]]['x'],
                                  self.cells[ring[i]]['y'] - self.cells[ring[j]]['y']) < 0.62
                       for i in range(len(ring)) for j in range(i + 2, len(ring)) if not (i == 0 and j == len(ring) - 1))
            if flat:
                del self.cells[ring[0]:]
                break
            out.append(ring)
            d += depth_step
        # середина: узлы решётки внутри последнего кольца, не ближе 0.6 к его клеткам
        if out:
            last = [(self.cells[i]['x'], self.cells[i]['y']) for i in out[-1]]

            def inside(x, y):
                c = False
                for k in range(len(last)):
                    (x1, y1), (x2, y2) = last[k], last[k - 1]
                    if (y1 > y) != (y2 > y) and x < x1 + (y - y1) * (x2 - x1) / (y2 - y1):
                        c = not c
                return c
            xs = [p[0] for p in last]; ys = [p[1] for p in last]
            core = []
            cx, cy = sum(xs) / len(xs), sum(ys) / len(ys)
            for j in range(-12, 13):
                for i in range(-20, 21):
                    x = cx + i * 0.72 + (0.36 if j % 2 else 0.0); y = cy + j * 0.62
                    if inside(x, y) and min(math.hypot(x - p[0], y - p[1]) for p in last) >= 0.6:
                        core.append(self.add(x, y, **kw))
            if core:
                out.append(core)
        return out

    def chain(self, x, y, ang, n, step, r, **kw):
        """Цепочка мелких клеток (жгутик, ресничка) от точки (x, y) по углу ang."""
        ids = []
        for k in range(1, n + 1):
            ids.append(self.add(x + math.cos(ang) * step * k, y + math.sin(ang) * step * k, r=r, **kw))
        return ids

    def nearest(self, x, y, pred=lambda c: True):
        return min((i for i, c in enumerate(self.cells) if pred(c)),
                   key=lambda i: math.hypot(self.cells[i]['x'] - x, self.cells[i]['y'] - y))

    # ---------- зашивка ----------
    def seal(self, iters=400):
        """Сетка без дыр и перекрёстков. Шейдер микроскопа строит поверхность из связей: грань в 4–5
        клеток без диагонали (обе диагонали чуть длиннее касания) он принимает за дырку в ткани и
        рисует вокруг неё край — резкий многоугольник с отверстием (запись 02.12); перекрещенные
        связи дают треугольники внахлёст. Чиним сдвигом клеток на сотые: диагональ дыры стягиваем
        до перекрытия, длинную из перекрещенных — растягиваем до зазора. Дыра — пара без связи,
        отрезок между которыми не пересекает ни одна связь, а вокруг середины клетки со всех сторон
        (снаружи у вогнутого края их нет — край не трогаем)."""
        C = self.cells
        N = len(C)
        keep = {(min(a, b), max(a, b)) for a, b in self.neural}

        def cross(p, q, r, s):
            def o(a, b, c): return (b[0] - a[0]) * (c[1] - a[1]) - (b[1] - a[1]) * (c[0] - a[0])
            return o(p, q, r) * o(p, q, s) < 0 and o(r, s, p) * o(r, s, q) < 0

        def move(i, j, target):
            a, b = C[i], C[j]
            dx, dy = b['x'] - a['x'], b['y'] - a['y']
            d = math.hypot(dx, dy)
            k = (d - target) / 2 / d
            a['x'] += dx * k; a['y'] += dy * k
            b['x'] -= dx * k; b['y'] -= dy * k

        for it in range(iters):
            P = [(c['x'], c['y']) for c in C]
            links = [(a, b) for a in range(N) for b in range(a + 1, N)
                     if math.hypot(P[a][0] - P[b][0], P[a][1] - P[b][1]) < C[a]['r'] + C[b]['r'] - 1e-4]
            fixed = 0
            # почти касание: в связь
            for a in range(N):
                for b in range(a + 1, N):
                    rr = C[a]['r'] + C[b]['r']
                    d = math.hypot(P[a][0] - P[b][0], P[a][1] - P[b][1])
                    if rr - 0.02 <= d < rr + 0.01:
                        move(a, b, rr - 0.04); fixed += 1
            if fixed:
                continue
            # перекрещенные связи: длинную — в зазор
            for i in range(len(links)):
                a, b = links[i]
                for j in range(i + 1, len(links)):
                    c, d = links[j]
                    if len({a, b, c, d}) == 4 and cross(P[a], P[b], P[c], P[d]):
                        la = math.hypot(P[a][0] - P[b][0], P[a][1] - P[b][1])
                        lc = math.hypot(P[c][0] - P[d][0], P[c][1] - P[d][1])
                        (x, y) = (a, b) if la / (C[a]['r'] + C[b]['r']) > lc / (C[c]['r'] + C[d]['r']) else (c, d)
                        if (min(x, y), max(x, y)) in keep:          # нейросвязь рвать нельзя — разводим другую
                            (x, y) = (c, d) if (x, y) == (a, b) else (a, b)
                        move(x, y, C[x]['r'] + C[y]['r'] + 0.04); fixed += 1
                        break
                if fixed:
                    break
            if fixed:
                continue
            # дыры: пары без связи, ничем не перегороженные и окружённые клетками
            linkset = set(links)
            for a in range(N):
                for b in range(a + 1, N):
                    if (a, b) in linkset:
                        continue
                    rr = C[a]['r'] + C[b]['r']
                    d = math.hypot(P[a][0] - P[b][0], P[a][1] - P[b][1])
                    if d > 1.6 * rr:
                        continue
                    if any(cross(P[a], P[b], P[c], P[e]) for c, e in links if len({a, b, c, e}) == 4):
                        continue
                    # клетка на самом отрезке (ряд решётки через одну) — тоже перегородка
                    def near_seg(k):
                        ux, uy = P[b][0] - P[a][0], P[b][1] - P[a][1]
                        t = ((P[k][0] - P[a][0]) * ux + (P[k][1] - P[a][1]) * uy) / (ux * ux + uy * uy)
                        return 0 < t < 1 and math.hypot(P[a][0] + ux * t - P[k][0], P[a][1] + uy * t - P[k][1]) < 0.3 * rr
                    if any(near_seg(k) for k in range(N) if k not in (a, b)):
                        continue
                    mx, my = (P[a][0] + P[b][0]) / 2, (P[a][1] + P[b][1]) / 2
                    angs = sorted(math.atan2(P[k][1] - my, P[k][0] - mx) for k in range(N)
                                  if k not in (a, b) and math.hypot(P[k][0] - mx, P[k][1] - my) < 1.1 * rr)
                    if len(angs) < 2:
                        continue
                    # вместе с самими a и b (они по разные стороны середины)
                    angs = sorted(angs + [math.atan2(P[a][1] - my, P[a][0] - mx), math.atan2(P[b][1] - my, P[b][0] - mx)])
                    gap = max([angs[k + 1] - angs[k] for k in range(len(angs) - 1)] + [angs[0] + 2 * math.pi - angs[-1]])
                    if gap < math.radians(150):
                        move(a, b, rr - 0.05); fixed += 1
                        break
                if fixed:
                    break
            if not fixed:
                return it
        raise AssertionError(f'{self.name}: зашивка не сошлась')

    # ---------- сборка ----------
    def build(self, out_dir, root=None, fine_reason=None):
        print(f'  {self.name}: зашивка за {self.seal()} шагов')
        cells = self.cells
        N = len(cells)
        if root is None:
            cx = sum(c['x'] for c in cells) / N; cy = sum(c['y'] for c in cells) / N
            root = self.nearest(cx, cy, lambda c: c['r'] == 0.5)
        order = [root] + [i for i in range(N) if i != root]
        remap = {old: new for new, old in enumerate(order)}
        cells = [cells[i] for i in order]
        neural = [(remap[a], remap[b]) for a, b in self.neural]
        # в положительный квадрант с запасом
        mx = min(c['x'] - c['r'] for c in cells) - 0.6
        my = min(c['y'] - c['r'] for c in cells) - 0.6
        for c in cells:
            c['x'] -= mx; c['y'] -= my
        W = max(c['x'] + c['r'] for c in cells) + 0.6
        H = max(c['y'] + c['r'] for c in cells) + 0.6
        nb = [[] for _ in range(N)]
        links = []
        near = []
        for a in range(N):
            for b in range(a + 1, N):
                ca, cb = cells[a], cells[b]
                d = math.hypot(ca['x'] - cb['x'], ca['y'] - cb['y'])
                rr = ca['r'] + cb['r']
                if d < rr - 1e-4:
                    nb[a].append(b); nb[b].append(a); links.append([a, b])
                elif d < rr:
                    near.append((a, b, d, rr))
        assert not near, f'{self.name}: клетки без связи перекрываются: {near[:5]}'
        # треугольники из одних мышц шейдер рисует резким тёмным многоугольником
        mus = {i for i, c in enumerate(cells) if c['type'] == 'muscle'}
        pure = sum(1 for a in mus for b in nb[a] if b > a and b in mus for c in nb[b] if c > b and c in mus and c in nb[a])
        if pure:
            print(f'  ! {self.name}: треугольников из одних мышц: {pure}')
        for a, b in neural:
            assert b in nb[a], f'{self.name}: нейросвязь {a}->{b} без физической связи'
        # связность
        seen = {0}; st = [0]
        while st:
            u = st.pop()
            for v in nb[u]:
                if v not in seen:
                    seen.add(v); st.append(v)
        assert len(seen) == N, f'{self.name}: тело несвязно ({len(seen)} из {N})'

        layout = dict(width=round(W, 3), height=round(H, 3), cells=[], links=links)
        for c in cells:
            e = dict(type=c['type'], x=round(c['x'], 4), y=round(c['y'], 4))
            if c['r'] != 0.5:
                e['radius'] = c['r']
                e['fineDetailReason'] = fine_reason or 'Пользователь попросил существ, похожих на микроорганизмы: жгутики и реснички тоньше клетки'
            if c['type'] in DIRECTED:
                e['angle'] = round(c.get('arrow', 0.0), 5)
            layout['cells'].append(e)

        # ---------- стадии ----------
        def ang(a, b):
            return math.atan2(cells[b]['y'] - cells[a]['y'], cells[b]['x'] - cells[a]['x'])
        dist = {0: 0}; q = [0]
        for u in q:
            for v in nb[u]:
                if v not in dist:
                    dist[v] = dist[u] + 1; q.append(v)
        born = {0: 0.0}
        stages = []
        while len(born) < N:
            cand = [v for v in range(N) if v not in born and any(u in born for u in nb[v])]
            cand.sort(key=lambda v: (dist[v], -sum(1 for u in nb[v] if u in born), v))
            chosen, used, chosen_set = [], set(), set()
            for v in cand:
                if any(u in chosen_set for u in nb[v]):
                    continue
                parents = [u for u in nb[v] if u in born and u not in used]
                if not parents:
                    continue
                p = min(parents, key=lambda u: (cells[u]['r'] != 0.5, dist[u], u))
                used.add(p); chosen_set.add(v); chosen.append((v, p))
            assert chosen, f'{self.name}: рост застрял'
            stage = {}
            for v, p in chosen:
                pl = {str(u): {'length': round(math.hypot(cells[u]['x'] - cells[v]['x'], cells[u]['y'] - cells[v]['y']), 5)}
                      for u in nb[v] if u in born}
                act = {'id': v, 'angle': round(wrap(ang(p, v) - born[p]), 6), 'physicalLink': pl,
                       'cellType': 'leaf', 'color': abgr(cells[v]['color'])}
                if cells[v]['r'] != 0.5:
                    act['radius'] = cells[v]['r']
                stage[str(p)] = {'divide': act}
            for v, p in chosen:
                born[v] = ang(p, v)
            stages.append({'cellActions': stage})

        incoming = {}
        for a, b in neural:
            incoming.setdefault(b, []).append(a)
        mut = {}
        for i, c in enumerate(cells):
            if c['type'] == 'leaf' and 'f' not in c and i not in incoming and i != 0:
                continue
            m = {'cellType': c['type'], 'color': abgr(c['color'])}
            if c['r'] != 0.5:
                m['radius'] = c['r']
            if c['type'] in DIRECTED:
                m['angleDirected'] = round(wrap(c.get('arrow', 0.0) - born[i]), 6)
            if 'f' in c:
                f = c['f']
                m.update({'funActivation': f[0], 'a': f[1], 'b': f[2], 'c': f[3], 'isSum': f[4] if len(f) > 4 else True})
            if i in incoming:
                m['physicalLink'] = {str(a): {'isNeuronal': True, 'directedNeuronLink': i} for a in incoming[i]}
            mut[str(i)] = {'mutate': m}
        stages.append({'cellActions': mut})
        os.makedirs(out_dir, exist_ok=True)
        json.dump(layout, open(os.path.join(out_dir, self.name + '.layout.json'), 'w'))
        json.dump(stages, open(os.path.join(out_dir, self.name + '.stages.json'), 'w'))
        self.final = cells
        print(f'{self.name}: клеток {N}, связей {len(links)}, стадий {len(stages)}, нейросвязей {len(neural)}, '
              f'макет {W:.1f}×{H:.1f}')
        return remap
