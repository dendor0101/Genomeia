# Существа фона меню (04.12, просьба автора): вместо одного мышечного кольца, которое сокращается разом,
# — несколько отдельных дуг мышц, у каждой свой мотонейрон со своей фазой. Сокращение бежит по телу
# волной, и тело сжимается неравномерно.
#
# ПОЧЕМУ ДУГИ, А НЕ НЕЙРОСВЯЗИ. Мотонейрон в игре управляет всем связным куском мышц (MotorNeuron.kt,
# кластер — связная по физическим связям группа Muscle + MotorNeuron во взрослом теле). Чтобы куски
# сокращались в разное время, они не должны касаться друг друга: между дугами остаётся одна
# немышечная клетка. Соседи по кольцу через одну дальше 1.0 (шаг кольца 0.72) — не связаны.
#
# ФАЗА. Часы `time` выдают время + номер клетки; номер целый, при BEAT кратном 2π он фазу не сдвигает
# (см. chlamy2.py ролика 02.12). Фаза дуги задаётся положением её середины.
#
# python -I menu_creatures.py <вид> <имя> [поворот°] [параметр]
#   chlamy (параметр — асимметрия движителей) · tardigrade · worm (параметр — длина)
import math, os, sys
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from creature import Body

KIND = sys.argv[1]
NAME = sys.argv[2]
ROT = math.radians(float(sys.argv[3])) if len(sys.argv) > 3 else 0.0
PARAM = float(sys.argv[4]) if len(sys.argv) > 4 else None
OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'gen')
GREEN, CLEAR, VIOLET, BLUE, MUSCLE, CHAM = 0x5f9a2a, 0xdfe8d0, 0x8a5aa8, 0x3a7ab8, 0xc05070, 0xc0a040
EYE_RED, NEURON = 0xd03030, 0x8a5aa8
ZERO = ('linear', 0.0, 0.0, 0.0)
BEAT = 4 * math.pi                         # доля 0.5 с игры (≈ 2 с меню при 15 UPS)
SQUEEZE = -0.4                             # −0.75 сминала ткань в складки (ролик 02.12)
FINE = 'Пользователь попросил микроорганизмы для фона меню: жгутики, реснички и ножки тоньше клетки'


def dist(b, i, j):
    return math.hypot(b.cells[i]['x'] - b.cells[j]['x'], b.cells[i]['y'] - b.cells[j]['y'])


def big(c):
    return c['r'] == 0.5


def sample(P, t):
    u = (t % 1.0) * len(P)
    k = int(u) % len(P)
    f = u - int(u)
    a, c = P[k], P[(k + 1) % len(P)]
    return a[0] + (c[0] - a[0]) * f, a[1] + (c[1] - a[1]) * f


def outline_hw(hw, x0, x1, n=200):
    """Тело вдоль оси x: полуширина hw(x) на [x0, x1], отступ d внутрь."""
    cache = {}

    def shape(t, d):
        if d not in cache:
            xs = [x0 + (x1 - x0) * k / (n - 1) for k in range(n)]
            top = [(x, hw(x) - d) for x in xs if hw(x) - d > 0.02 and x0 + d * 0.6 <= x <= x1 - d * 0.6]
            if len(top) < 3:
                top = [(0.5 * (x0 + x1), 0.01), (0.5 * (x0 + x1) + 0.01, 0.01), (0.5 * (x0 + x1) + 0.02, 0.01)]
            cache[d] = top + [(x, -y) for x, y in reversed(top)]
        return sample(cache[d], t)
    return shape


def wave(b, ring, segs, fiber, phase, beat=BEAT, squeeze=SQUEEZE, start=0):
    """Мышечное кольцо дугами: ring — клетки кольца по порядку обхода, segs дуг, между дугами одна
    немышечная клетка. phase(x, y) — фаза дуги по её середине; fiber(x, y) — направление волокна.
    Мотонейрон — первая клетка дуги, часы — его немышечный сосед вне колец мышц. Возвращает часы."""
    # Зашивка (Body.seal) стягивает диагонали «дыр» и связывает клетки через зазор — дуги слипались.
    # Поэтому сначала окончательная геометрия, потом разметка; build зашивает повторно впустую.
    b.seal()
    n = len(ring)
    ring = ring[start % n:] + ring[:start % n]
    link = lambda i, j: dist(b, i, j) < b.cells[i]['r'] + b.cells[j]['r']
    bounds = [round(k * n / segs) for k in range(segs + 1)]
    arcs = [ring[bounds[k]:bounds[k + 1] - 1] for k in range(segs)]     # последняя клетка дуги — зазор
    taken = {i for a in arcs for i in a}
    picks = []
    for arc in arcs:
        assert len(arc) >= 2, f'{b.name}: дуга короче двух клеток'
        chosen = []
        for i in arc[1:]:
            if any(link(i, j) and link(i, m) and link(j, m) for j in chosen for m in chosen if j < m):
                continue
            chosen.append(i)
        picks.append([arc[0]] + chosen)
    # Где кольцо круто гнётся (концы тела, узкий червяк), клетки через зазор касаются — дуги слиплись бы
    # в один кусок с двумя мотонейронами. Такую мышцу оставляем немышечной (с запасом на зашивку).
    touch = lambda i, j: dist(b, i, j) < b.cells[i]['r'] + b.cells[j]['r'] + 0.005
    for k, p in enumerate(picks):
        for q in picks[k + 1:]:
            for j in list(q[1:]) + list(p[1:]):
                other = q if j in p else p
                if j in (p + q) and any(touch(j, o) for o in other) and j not in (p[0], q[0]):
                    (p if j in p else q).remove(j)
            assert not any(touch(i, j) for i in p for j in q), f'{b.name}: мотонейроны соседних дуг касаются'
    # мышцы, оторванные от мотонейрона пропуском, — свой кусок без управления: не сокращался бы
    for p in picks:
        seen, st = {p[0]}, [p[0]]
        while st:
            u = st.pop()
            for v in p:
                if v not in seen and link(u, v):
                    seen.add(v); st.append(v)
        p[:] = [i for i in p if i in seen]
    clocks = []
    for arc, pick in zip(arcs, picks):
        motor, chosen = pick[0], pick[1:]
        assert chosen, f'{b.name}: в дуге не осталось мышц'
        mx = sum(b.cells[i]['x'] for i in arc) / len(arc)
        my = sum(b.cells[i]['y'] for i in arc) / len(arc)
        for i in chosen:
            b.cells[i].update(type='muscle', color=MUSCLE, f=('step_le', 0.5, 0.0, squeeze))
        b.cells[motor].update(type='motor_neuron', color=VIOLET, f=('sin', beat, phase(mx, my), 1.0),
                              arrow=fiber(mx, my))
        # часы: уже назначенные рядом — переиспользовать, иначе ближайший немышечный сосед
        ok = [i for i, c in enumerate(b.cells) if big(c) and i not in taken
              and c['type'] not in ('muscle', 'motor_neuron') and dist(b, i, motor) < 0.95]
        assert ok, f'{b.name}: у мотонейрона нет соседа под часы'
        near_clock = [i for i in ok if i in clocks]
        clock = near_clock[0] if near_clock else min(ok, key=lambda i: dist(b, i, motor))
        if clock not in clocks:
            b.cells[clock].update(type='neuron', color=VIOLET, f=('time', 0.0, 0.0, 0.0))
            clocks.append(clock)
        b.neural.append((clock, motor))
    return clocks


def check_clusters(b, segs):
    """Кусков мышц (связных Muscle + MotorNeuron во взрослом теле) ровно segs, в каждом один мотонейрон."""
    C = b.final
    N = len(C)
    mus = [i for i, c in enumerate(C) if c['type'] in ('muscle', 'motor_neuron')]
    ms = set(mus)
    seen, comps = set(), []
    for s in mus:
        if s in seen:
            continue
        comp, st = [], [s]
        seen.add(s)
        while st:
            u = st.pop(); comp.append(u)
            for v in ms:
                if v not in seen and math.hypot(C[u]['x'] - C[v]['x'], C[u]['y'] - C[v]['y']) < C[u]['r'] + C[v]['r'] - 1e-4:
                    seen.add(v); st.append(v)
        comps.append(comp)
    motors = [sum(1 for i in c if C[i]['type'] == 'motor_neuron') for c in comps]
    print(f'  кусков мышц {len(comps)} (нужно {segs}), мотонейронов в кусках {motors}')
    assert len(comps) == segs and all(m == 1 for m in motors), f'{b.name}: куски мышц слиплись'


def rotate(b):
    for c in b.cells:
        x, y = c['x'], c['y']
        c['x'], c['y'] = x * math.cos(ROT) - y * math.sin(ROT), x * math.sin(ROT) + y * math.cos(ROT)
        if 'arrow' in c:
            c['arrow'] += ROT


def free(b, ids):
    return [i for i in ids if b.cells[i]['type'] == 'tail' and b.cells[i]['f'] == ZERO]


def spots(b, ids, pts, **kw):
    for x, y in pts:
        c = free(b, ids)
        i = min(c, key=lambda i: math.hypot(b.cells[i]['x'] - x, b.cells[i]['y'] - y))
        b.cells[i].update(**kw)


CHAM_KW = dict(type='chameleon', color=CHAM, f=('linear', 0.0, 1.0, 0.0))
EYE_KW = dict(type='eye', color=BLUE, f=ZERO, arrow=0.0)
NUC_KW = dict(type='neuron', color=VIOLET, f=ZERO)
CL = dict(type='tail', color=CLEAR, f=ZERO, arrow=0.0)


# ---------------------------------------------------------------- хламидомонада
def chlamy():
    """chlamy2.py ролика 02.12, но мышечное кольцо — 4 дуги, фаза по углу вокруг тела: сокращение
    обегает тело по кругу, тело переваливается, а не пульсирует целиком."""
    AL, AR = 1.0, (PARAM if PARAM is not None else 1.0)
    A, B = 3.1, 2.35
    PH = math.pi / 2 + BEAT * 0.05
    b = Body(NAME)
    rings = b.rings(lambda t, d: ((A - d) * math.cos(2 * math.pi * t), (B - d) * math.sin(2 * math.pi * t)),
                    type='leaf', color=GREEN)
    allc = [i for r in rings for i in r]
    near = lambda x, y, pred=lambda c: True: b.nearest(x, y, lambda c: c['r'] == 0.5 and pred(c))
    for i in allc:
        c = b.cells[i]
        if c['x'] > A - 1.25:
            c.update(type='tail', color=CLEAR, f=ZERO, arrow=math.pi)
            if i in rings[0] and abs(c['y']) < 0.9:
                c['f'] = ('linear', 0.0, 0.8, 0.0)
    # кольцо мышц начинается спереди (как у chlamy2 — мотонейрон спереди, часы перед ним)
    ring = rings[2]
    front = max(range(len(ring)), key=lambda k: b.cells[ring[k]]['x'])
    clocks = wave(b, ring, 4, lambda x, y: math.pi / 2, lambda x, y: PH + math.atan2(y, x), start=front)
    clock = max(clocks, key=lambda i: b.cells[i]['x'])
    movers = []
    for side, amp in ((1, AL), (-1, AR)):
        cc = b.cells[clock]
        m = near(cc['x'] + 0.3, cc['y'] + side * 0.72, lambda c: c['type'] == 'tail' and c['f'] == ZERO)
        if dist(b, m, clock) >= 0.99:
            m = near(cc['x'], cc['y'] + side * 0.72, lambda c: c['type'] in ('tail', 'leaf') and c.get('f', ZERO) == ZERO)
        assert dist(b, m, clock) < 0.99, 'движитель не сосед часов'
        b.cells[m].update(type='tail', color=CLEAR, arrow=math.pi, f=('sin', BEAT, PH, amp))
        movers.append(m)
        b.neural.append((clock, m))
    pyr = near(-0.75, 0.0, lambda c: c['type'] == 'leaf')
    b.cells[pyr].update(type='chameleon', color=CHAM, f=('linear', 0.0, 1.0, 0.0))
    nuc = near(0.6, 0.0, lambda c: c['type'] == 'leaf')
    b.cells[nuc].update(type='neuron', color=NEURON, f=ZERO)
    eye = near(A - 1.55, B - 0.75, lambda c: c['type'] == 'leaf')
    b.cells[eye].update(type='eye', color=EYE_RED, arrow=0.4, f=ZERO)
    for x, y in [(-1.9, 1.0), (-1.7, -1.15), (0.9, 1.45), (0.7, -1.5)]:
        i = near(x, y, lambda c: c['type'] == 'leaf')
        b.cells[i].update(type='chameleon', color=CHAM, f=('linear', 0.0, 1.0, 0.0))
    for side, m in zip((1, -1), movers):
        cm = b.cells[m]
        ang = side * math.radians(40)
        x0, y0 = cm['x'] + math.cos(ang) * 0.66, cm['y'] + math.sin(ang) * 0.66
        b.add(x0, y0, r=0.27, type='tail', color=CLEAR, f=ZERO)
        fa = ang + side * 0.18
        soft = b.chain(x0, y0, fa, 1, 0.42, 0.24, type='tail', color=CLEAR, f=ZERO)
        x1, y1 = b.cells[soft[-1]]['x'], b.cells[soft[-1]]['y']
        b.chain(x1, y1, fa + side * 0.1, 8, 0.38, 0.22, type='bone', color=CLEAR)
    tail_from = near(-A, 0.0)
    x, y, a = b.cells[tail_from]['x'] - 0.66, 0.0, math.pi
    prev_r = 0.42
    b.add(x, y, r=prev_r, type='tail', color=CLEAR, f=ZERO)
    for r in (0.36, 0.31, 0.27, 0.24, 0.22, 0.2):
        a += 0.12
        step = (prev_r + r) * 0.82
        x, y = x + math.cos(a) * step, y + math.sin(a) * step
        b.add(x, y, r=r, type='tail', color=CLEAR, f=ZERO)
        prev_r = r
    rotate(b)
    b.build(OUT, fine_reason=FINE)
    check_clusters(b, 4)


# ---------------------------------------------------------------- тихоходка
def tardigrade():
    """Тихоходка ролика 02.12 (creatures_c.py), мышечное кольцо — 6 дуг, фаза по x: волна сжатия бежит
    от головы (+x) к хвосту по обоим бокам — тело перистальтически «переливается»."""
    b = Body(NAME)
    A = 4.4
    hw = lambda x: 2.0 * max(0.0, 1 - abs(x / A) ** 2.6) ** 0.5
    rings = b.rings(outline_hw(hw, -A, A), **CL)
    allc = [i for r in rings for i in r]
    inner = [i for r in rings[2:] for i in r]
    for i in inner:
        c = b.cells[i]
        if -2.6 < c['x'] < 2.0 and abs(c['y']) < 0.5:
            c.update(type='leaf', color=GREEN)
            c.pop('f', None)
    spots(b, allc, [(-2.4, 1.0), (-0.8, -1.1), (0.6, 1.1), (1.8, -1.0), (-1.6, -1.0), (2.4, 0.9)], **CHAM_KW)
    spots(b, allc, [(3.7, 0.55), (3.7, -0.55)], **EYE_KW)
    spots(b, allc, [(3.0, 0.0), (2.9, 0.6), (2.9, -0.6)], **NUC_KW)
    for k, lx in enumerate((-2.9, -1.0, 0.9, 2.6)):
        for side in (1, -1):
            i = min(rings[0], key=lambda i: math.hypot(b.cells[i]['x'] - lx, b.cells[i]['y'] - side * hw(lx)))
            px, py, rp = b.cells[i]['x'], b.cells[i]['y'], 0.5
            leg = []
            for r in (0.42, 0.36):
                px, py = px, py + side * (rp + r) * 0.8
                leg.append(b.add(px, py, r=r, type='tail', color=CLEAR, f=ZERO))
                rp = r
            b.cells[leg[-1]].update(arrow=math.pi + side * 0.2, f=('linear', 0.0, 0.35 + 0.05 * k, 0.0))
            for dx in (-0.22, 0.22):
                b.add(px + dx, py + side * 0.46, r=0.2, type='tail', color=CLEAR, f=ZERO)
    ring = rings[1]
    head = max(range(len(ring)), key=lambda k: b.cells[ring[k]]['x'])
    PH = math.pi / 2
    # голова → хвост: sin(ωt + k·x) — у хвоста (x меньше) та же фаза позже
    wave(b, ring, 6, lambda x, y: 0.0, lambda x, y: PH + 0.55 * x, start=head)
    rotate(b)
    b.build(OUT, fine_reason=FINE)
    check_clusters(b, 6)


# ---------------------------------------------------------------- червячок
def worm():
    """Маленький прозрачный червячок с зелёной кишкой. Мышцы — внешнее кольцо, волокно вдоль тела,
    дуги сверху и снизу в противофазе, а по длине фаза сдвигается: бока сокращаются поочерёдно, и по
    телу бежит изгиб (как у нематоды). Спереди две реснички слабо тянут вперёд."""
    L = PARAM if PARAM is not None else 7.0
    A = L / 2
    W = 1.05
    hw = lambda x: W * max(0.0, 1 - abs(x / A) ** 3) ** 0.5
    b = Body(NAME)
    rings = b.rings(outline_hw(hw, -A, A), **CL)
    allc = [i for r in rings for i in r]
    inner = [i for r in rings[1:] for i in r]
    for i in inner:
        c = b.cells[i]
        if -A + 1.2 < c['x'] < A - 1.4:
            c.update(type='leaf', color=GREEN)
            c.pop('f', None)
    ring = rings[0]
    head = max(range(len(ring)), key=lambda k: b.cells[ring[k]]['x'])
    hx = max(b.cells[i]['x'] for i in ring)
    for side in (1, -1):
        b.add(hx + 0.35, side * 0.35, r=0.22, type='tail', color=CLEAR, arrow=math.pi, f=('linear', 0.0, 0.35, 0.0))
    spots(b, [i for i in inner], [(A - 1.0, 0.0)], **NUC_KW)
    PH = math.pi / 2
    K = 1.2 * math.pi / L             # за длину тела — больше полуволны изгиба
    segs = max(4, 2 * round(len(ring) / 9))
    wave(b, ring, segs, lambda x, y: 0.0, lambda x, y: PH + K * x + (math.pi if y > 0 else 0.0),
         beat=2 * math.pi, start=head)
    rotate(b)
    b.build(OUT, fine_reason=FINE)
    check_clusters(b, segs)


{'chlamy': chlamy, 'tardigrade': tardigrade, 'worm': worm}[KIND]()
