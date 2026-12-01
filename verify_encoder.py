import random

MAX_EDITS = 254

def write_overflow(out, value):
    if value < 0:
        return
    v = value
    while v >= 255:
        out.append(255)
        v -= 255
    out.append(v)

def write_substitute(out, offset, data, start, length):
    if length <= 0:
        return
    count = length - 1
    off_low = min(offset, 15)
    cnt_low = min(count, 7)
    out.append((off_low << 3) | cnt_low)
    write_overflow(out, offset - 15)
    write_overflow(out, count - 7)
    out.extend(data[start:start + length])

def write_repeat(out, offset, count, value):
    c = count - 2
    off_low = min(offset, 3)
    cnt_low = min(c, 31)
    out.append(0x80 | (off_low << 5) | cnt_low)
    write_overflow(out, offset - 3)
    write_overflow(out, c - 31)
    out.append(value)

def substitute_length(line, ref, start, end):
    if start >= end:
        return 0
    it1, it2 = start, start
    next1, next2 = start + 1, start + 1
    prev1 = start
    while next1 < end:
        if line[it1] == ref[it2] and line[next1] == ref[next2]:
            return it1 - start
        if line[it1] == line[next1] and line[it1] == line[prev1]:
            return prev1 - start
        prev1 = it1
        it1, it2 = next1, next2
        next1 += 1
        next2 += 1
    return end - start

def repeat_length(line, start, end):
    if start >= end:
        return 0
    v = line[start]
    i = start + 1
    while i < end and line[i] == v:
        i += 1
    return i - start

def encode_diff(line, ref):
    if all(b == 0 for b in line):
        return [0xFF]
    out = [0]
    edits = 0
    pos = 0
    end = len(line)
    while end > 0 and line[end - 1] == ref[end - 1]:
        end -= 1
    while pos < end:
        skipped = 0
        while pos + skipped < end and line[pos + skipped] == ref[pos + skipped]:
            skipped += 1
        pos += skipped
        if pos >= end:
            break
        edits += 1
        if edits == MAX_EDITS:
            write_substitute(out, skipped, line, pos, end - pos)
            break
        s = substitute_length(line, ref, pos, end)
        if s > 0:
            write_substitute(out, skipped, line, pos, s)
            pos += s
        else:
            r = repeat_length(line, pos, end)
            if r >= 2:
                write_repeat(out, skipped, r, line[pos])
                pos += r
            else:
                write_substitute(out, skipped, line, pos, 1)
                pos += 1
    out[0] = edits
    return out

def encode_abs(line):
    if all(b == 0 for b in line):
        return [0xFF]
    out = [1]
    write_substitute(out, 0, line, 0, len(line))
    return out

def read_overflow(data, i):
    total = 0
    while True:
        b = data[i]
        i += 1
        total += b
        if b != 255:
            break
    return total, i

def decode(encoded, size, reference=None):
    if encoded == [0xFF]:
        return [0] * size
    edits = encoded[0]
    result = list(reference) if reference is not None else [0] * size
    i = 1
    pos = 0
    for _ in range(edits):
        cmd = encoded[i]
        i += 1
        if cmd & 0x80:
            off = (cmd >> 5) & 3
            cnt = (cmd & 31) + 2
            if off == 3:
                extra, i = read_overflow(encoded, i)
                off += extra
            if (cmd & 31) == 31:
                extra, i = read_overflow(encoded, i)
                cnt += extra
            value = encoded[i]
            i += 1
            for j in range(pos + off, pos + off + cnt):
                if j < size:
                    result[j] = value
            pos += off + cnt
        else:
            off = (cmd >> 3) & 15
            cnt = (cmd & 7) + 1
            if off == 15:
                extra, i = read_overflow(encoded, i)
                off += extra
            if (cmd & 7) == 7:
                extra, i = read_overflow(encoded, i)
                cnt += extra
            for j in range(cnt):
                if pos + off + j < size:
                    result[pos + off + j] = encoded[i]
                i += 1
            pos += off + cnt
    return result

random.seed(7)
failures = 0
for trial in range(2000):
    size = random.randint(1, 320)
    ref = [random.choice([0, 0, 0, random.randint(0, 255)]) for _ in range(size)]
    line = [random.choice([ref[i] if i < len(ref) else 0, random.randint(0, 255)]) for i in range(size)]
    enc = encode_diff(line, ref)
    dec = decode(enc, size, ref)
    if dec != line:
        failures += 1
        if failures < 4:
            print("FAIL", size, enc[:20], [i for i in range(size) if dec[i] != line[i]][:10])
print("differential failures:", failures)

failures = 0
for trial in range(500):
    size = random.randint(1, 320)
    line = [random.randint(0, 255) for _ in range(size)]
    enc = encode_abs(line)
    dec = decode(enc, size)
    if dec != line:
        failures += 1
print("absolute failures:", failures)
