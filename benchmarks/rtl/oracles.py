#!/usr/bin/env python3
"""Independent cycle oracles for the bundled circuits. No HDL or tool output is read."""
from __future__ import annotations

import argparse
from dataclasses import dataclass
from pathlib import Path
from typing import Optional


def signed(v, width=32):
    return ((v + (1 << (width - 1))) % (1 << width)) - (1 << (width - 1))


def pack(*fields):
    """Least significant field comes first. Reject an overflow in the reference."""
    value = shift = 0
    for field, width in fields:
        if not 0 <= field < 1 << width:
            raise ValueError(f"{field} out of range for {width} bits")
        value |= int(field) << shift
        shift += width
    return value


def sequence(seed):
    # Fixed recurrence so vector hashes do not depend on a language's PRNG.
    while True:
        seed = (1664525 * seed + 1013904223) % 2**32
        yield seed


def t1():
    # Hand enumerated in order A+2*B. Nibble bits [3:0] are XOR,NOR,NAND,INV.
    for value, expected in enumerate([0b0111, 0b1010, 0b1011, 0]):
        yield 0, value, expected


def t2():
    q = 0
    yield 1, 0, 0
    values = [0, 1, 2, 127, 128, 254, 255]
    for a in values:
        for b in values:
            for operation in range(16):
                cin, mux, write = operation % 2, (operation // 2) % 4, operation // 8
                total = a + b + cin
                carry_bit = ((a % 2) + (b % 2) + cin) // 2
                y = [a, b, total % 256, q][mux]
                yield 0, a + 256*b + (operation << 16), pack((total, 9), (carry_bit, 1), (y, 8), (q, 8))
                if write:
                    q = y
    yield 1, 0, 0
    yield 0, 6 << 16, 0


def t3():
    yield 1, 0, 0
    regs, counter = [0]*16, 0
    patterns = [0x3000000, 0x1000000] + [v % (1 << 26) for _, v in zip(range(640), sequence(3))]
    for s in patterns:
        a, b = regs[s & 15], regs[(s >> 4) & 15]
        alu = [a+b, a-b, a & b, a | b, a ^ b, a * 2**(b % 8),
               signed(a, 8) // 2**(b % 8), signed(a, 8) < signed(b, 8)]
        y = int(alu[(s >> 8) & 7]) % 256
        yield 0, s, pack((y, 8), (b, 8), (a, 8), (counter, 8))
        if s & 0x800:
            regs[(s >> 12) & 15] = (s >> 16) & 255
        if s & (1 << 24):
            counter = (counter + (-1 if s & (1 << 25) else 1)) % 256


def t4():
    # Accumulate 5+4+3+2+1 in RAM, then test rotation, overflow, jump and illegal op.
    programs = [
        [(0, 5), (4, 1), (6, 0), (4, 0), (5, 1), (2, 1), (7, 1), (5, 0), (9, 0)],
        [(0, 129), (10, 0), (3, 255), (1, 6), (8, 6), (0, 0), (9, 0)],
        [(123, 14)],
    ]
    for program, final in zip(programs, [15, 2, 0]):
        yield 1, 0, 0
        ram, pc, acc, stop, fault = [0]*16, 0, 0, False, False
        for _ in range(100):
            op, val = program[pc] if pc < len(program) else (0, 0)
            data = ram[val % 16]
            yield 0, op*256+val, pack((pc, 8), (acc, 8), (data, 8), (stop, 1), (fault, 1))
            if stop or fault:
                if final != acc or (fault != (program[0][0] == 123)):
                    raise ValueError("8-bit reference program failed its postcondition")
                break
            pc = (pc + 1) % 256
            if op == 4:
                ram[val % 16] = acc
            elif op == 7:
                pc = val if acc else pc
            elif op == 8:
                pc = val
            elif op == 9:
                stop = True
            elif op in {0, 1, 2, 3, 5, 6, 10}:
                acc = {0: val, 1: acc+val, 2: acc-val, 3: acc ^ val, 5: data,
                       6: acc+data, 10: 2*acc+acc//128}[op] % 256
            else:
                fault = True
        else:
            raise ValueError("8-bit program did not terminate")


MASK = 0xffffffff
R = dict(ADD=0, SUB=256, SLL=1, SLT=2, SLTU=3, XOR=4, SRL=5, SRA=261, OR=6, AND=7)
I = dict(ADDI=0, SLLI=1, SLTI=2, SLTIU=3, XORI=4, SRLI=5, SRAI=261, ORI=6, ANDI=7)
BRANCH = dict(BEQ=0, BNE=1, BLT=4, BGE=5, BLTU=6, BGEU=7)
LOAD = dict(LB=0, LH=1, LW=2, LBU=4, LHU=5)
STORE = dict(SB=0, SH=1, SW=2)
SPECIAL = dict(ECALL=0x73, EBREAK=0x100073, FENCE=0x0ff0000f, INVALID=0xffffffff,
               BAD_SHIFT=0x02001013, BAD_LOAD=0x00003003, BAD_REG=0x02000033)
BASE = set(R) | set(I) | set(BRANCH) | set(LOAD) | set(STORE) | {
    "ECALL", "EBREAK", "FENCE", "LUI", "AUIPC", "JAL", "JALR"}


@dataclass(frozen=True)
class Insn:
    op: str
    dst: int = 0
    a: int = 0
    b: int = 0
    imm: int = 0

    def encode(self):
        op, d, x, y, k = self.op, self.dst << 7, self.a << 15, self.b << 20, self.imm
        if op in SPECIAL:
            return SPECIAL[op]
        if op in {"LUI", "AUIPC"}:
            return k << 12 | d | (0x37 if op == "LUI" else 0x17)
        if op in R:
            return (R[op] >> 3) << 25 | y | x | (R[op] & 7) << 12 | d | 0x33
        if op in I or op in LOAD or op == "JALR":
            code = 0x13 if op in I else 0x03 if op in LOAD else 0x67
            f = I.get(op, LOAD.get(op, 0))
            return ((k & 4095) | ((f >> 3) << 5)) << 20 | x | (f & 7) << 12 | d | code
        if op in STORE:
            return ((k >> 5) & 127) << 25 | y | x | STORE[op] << 12 | (k & 31) << 7 | 0x23
        if op in BRANCH:
            return ((k >> 12) & 1) << 31 | ((k >> 5) & 63) << 25 | y | x | BRANCH[op] << 12 | \
                ((k >> 1) & 15) << 8 | ((k >> 11) & 1) << 7 | 0x63
        if op == "JAL":
            return ((k >> 20) & 1) << 31 | ((k >> 1) & 1023) << 21 | ((k >> 11) & 1) << 20 | \
                ((k >> 12) & 255) << 12 | d | 0x6f
        raise ValueError(op)


@dataclass(frozen=True)
class Bus:
    address: int = 0
    data: int = 0
    mask: int = 0
    valid: bool = False

    def encode(self):
        return pack((self.address, 32), (self.data, 32), (self.mask, 4), (self.valid, 1))


def access(op, addr, data=0):
    width = {"B": 1, "H": 2, "W": 4}[op[1]]
    if addr % width:
        return None
    if op in LOAD:
        return Bus(addr, valid=True)
    enabled = ((1 << width)-1) << (addr % 4)
    shifted = (data % (256**width)) * 256**(addr % 4)
    return Bus(addr, shifted, enabled, True)


class Cpu:
    """Instruction semantics applied to mnemonic operands, independent of instruction decoding."""
    def __init__(self):
        self.rf = [0]*32
        self.pc = 0
        self.halted = False

    def request(self, insn):
        if self.halted or insn.op not in LOAD and insn.op not in STORE:
            return Bus()
        return access(insn.op, (self.rf[insn.a]+insn.imm) & MASK, self.rf[insn.b])

    def step(self, insn, data, ready):
        op, k = insn.op, insn.imm
        pc = self.pc
        next_pc = pc+4
        req = self.request(insn)
        trap = self.halted or req is None or op in {"ECALL", "EBREAK"} or op not in BASE
        req = req or Bus()
        write = None
        a, b = self.rf[insn.a], self.rf[insn.b]
        if op in I or op in R:
            b = k & MASK if op in I else b
            typ = op[:-1] if op in I else op
            if op == "SLTIU":
                typ = "SLTU"
            write = dict(ADD=a+b, SUB=a-b, SLL=a*2**(b % 32), SRL=a//2**(b % 32),
                         SRA=signed(a)//2**(b % 32), XOR=a ^ b, OR=a | b, AND=a & b,
                         SLT=signed(a) < signed(b), SLTU=a < b)[typ]
        if op in {"LUI", "AUIPC"}:
            write = 4096*k + (pc if op == "AUIPC" else 0)
        if op in {"JAL", "JALR"}:
            write = next_pc
            next_pc = pc+k if op == "JAL" else (a+k) & ~1
        if op in BRANCH and dict(BEQ=a == b, BNE=a != b, BLT=signed(a) < signed(b),
                                  BGE=signed(a) >= signed(b), BLTU=a < b, BGEU=a >= b)[op]:
            next_pc = pc+k
        if op in LOAD and req.valid:
            width = 2**(LOAD[op] % 4)
            chunk = data.to_bytes(4, "little")[req.address % 4:][:width]
            write = int.from_bytes(chunk, "little", signed=not op.endswith("U"))
        trap = trap or next_pc % 4 != 0
        retire = not trap and (ready or not req.valid)
        rd = insn.dst if retire and write is not None else 0
        if trap:
            self.halted = True
        if retire:
            self.pc = next_pc & MASK
        if rd:
            self.rf[rd] = int(write) & MASK
        return pack((pc, 32), (rd, 8), (self.rf[rd], 32), (req.encode(), 69), (trap, 1), (retire, 1))


def t5():
    setup = [Insn("ADDI", 1, imm=-9), Insn("ADDI", 2, imm=3), Insn("LUI", 3, imm=0x80000),
             Insn("AUIPC", 4, imm=0xfffff), Insn("ADDI", 0, 2, imm=19)]
    program = setup + [Insn(op, 5, 1, 2) for op in R]
    for imm in (-2048, -1, 0, 31, 2047):
        program += [Insn(op, 6, 3, imm=imm % 32 if op in ("SLLI", "SRLI", "SRAI") else imm) for op in I]
    for op in BRANCH:
        for a, b in ((1, 2), (2, 1), (2, 2)):
            program.append(Insn(op, a=a, b=b, imm=-12 if a == 1 else 8))
    program += [Insn("JAL", 7, imm=-4092), Insn("JALR", 8, 2, imm=2), Insn("FENCE")]
    for op in list(LOAD) + list(STORE):
        width = {"B": 1, "H": 2, "W": 4}[op[1]]
        program += [Insn(op, 9 if op in LOAD else 0, 0, 1, k) for k in range(-4, 4, width)]
    program += [Insn("BNE", a=2, b=2, imm=2), Insn("LW", 0, imm=0), Insn("ECALL")]
    rng = sequence(0x5151)
    stress = [Insn("ADDI", i, imm=next(rng) % 4096-2048) for i in range(1, 32)]
    for _ in range(512):
        v = next(rng)
        stress.append(Insn(list(R)[v % 10], (v >> 8) % 32, (v >> 13) % 32, (v >> 18) % 32))
    stress += [Insn("ADDI", 31, i) for i in range(32)] + [Insn("EBREAK")]
    invalid = [Insn("LH", 1, imm=1), Insn("LW", 0, imm=2), Insn("SH", b=2, imm=1), Insn("SW", b=2, imm=3),
               Insn("JAL", 1, imm=2), Insn("JALR", 1, imm=3), Insn("BEQ", imm=2),
               Insn("INVALID"), Insn("BAD_REG"), Insn("BAD_SHIFT"), Insn("BAD_LOAD")]
    exercised = set()
    for case in [program, stress] + [[insn] for insn in invalid]:
        yield 1, 0, 0
        model = Cpu()
        for insn in case:
            exercised.add(insn.op)
            if model.halted:
                raise ValueError(f"unreachable reference instruction {insn}")
            word = 0x80ff7f01
            if insn.op in STORE or insn.op in LOAD:
                yield 0, insn.encode() + (word << 32) + (1 << 64), model.step(insn, word, False)
            if not model.halted:
                yield 0, insn.encode() + (word << 32), model.step(insn, word, True)
        if not model.halted:
            raise ValueError("expected an execution environment trap")
        nop = Insn("ADDI", 1, imm=12)
        yield 0, nop.encode(), model.step(nop, 0, True)
    if len(BASE) != 40 or BASE - exercised:
        raise ValueError("incomplete RV32I coverage")


class Fabric:
    def __init__(self):
        # The oracle has one authoritative byte array. A cache holds tags only.
        self.ram = bytearray(64)
        self.present = {}
        self.refill: Optional[int] = None
        self.gpio = self.timer = self.compare = self.hits = self.misses = 0

    def step(self, req):
        address = (req.address & 127) // 4 * 4
        slot = (address // 4) % 4
        irq = 0 < self.compare <= self.timer
        peripherals = {64: self.gpio, 68: self.timer, 72: self.compare, 76: int(irq)}
        hit = req.valid and address < 64 and self.present.get(slot) == address
        ready = req.valid and (address >= 64 or hit or self.refill == address)
        self.refill = address if req.valid and not ready else None
        self.hits += int(hit)
        self.misses += int(self.refill is not None)
        value = 0
        if ready:
            if address < 64:
                self.present[slot] = address
                value = int.from_bytes(self.ram[address:address+4], "little")
            else:
                value = peripherals.get(address, 0)
        trace = pack((value, 32), (self.gpio, 32), (self.timer, 32), (ready, 1), (hit, 1), (irq, 1))
        if ready and req.mask:
            update = bytearray(value.to_bytes(4, "little"))
            for lane, byte in enumerate(req.data.to_bytes(4, "little")):
                if req.mask & (1 << lane):
                    update[lane] = byte
            if address < 64:
                self.ram[address:address+4] = update
            if address == 64:
                self.gpio = int.from_bytes(update, "little")
            if address == 72:
                self.compare = int.from_bytes(update, "little")
        self.timer = (self.timer+1) & MASK
        return value, ready, trace


def t6():
    yield 1, 0, 0
    m = Fabric()
    requests = [Bus(), Bus(72, 12, 15, True), Bus(0, 0xabcdef98, 15, True),
                Bus(0, valid=True), Bus(0, 0x00450000, 4, True), Bus(16, 5, 15, True),
                Bus(0, valid=True), Bus(64, 0xaaff22cc, 5, True), Bus(64, valid=True),
                Bus(68, valid=True), Bus(76, valid=True), Bus(76, valid=True)]
    rng = sequence(0x600d)
    for i in range(256):
        target = next(rng) >> 25
        requests.append(Bus(target, next(rng), i % 16, True))
        requests.append(Bus(target, valid=True))
    for req in requests:
        for tick in range(2):
            _, ready, trace = m.step(req)
            yield 0, req.encode(), trace
            if not req.valid or ready:
                break
        else:
            raise ValueError("uncompleted memory request")
    if min(m.hits, m.misses) < 30:
        raise ValueError("too few hits or misses")


def t7():
    # Firmware computes a triangular number, saves it, evicts the line, reloads it
    # twice, polls a timer comparator and sends the value to GPIO.
    for n in (1, 10, 31):
        program = [
            Insn("ADDI", 1, imm=n), Insn("ADDI", 2, imm=0),
            Insn("ADD", 2, 2, 1), Insn("ADDI", 1, 1, imm=-1), Insn("BNE", a=1, imm=-8),
            Insn("SW", b=2), Insn("SW", b=0, imm=16), Insn("LW", 3), Insn("LW", 4),
            Insn("BNE", a=3, b=4, imm=32),
            Insn("ADDI", 5, imm=120), Insn("SW", b=5, imm=72),
            Insn("LW", 6, imm=76), Insn("BEQ", a=6, imm=-4),
            Insn("SW", b=3, imm=64), Insn("LW", 7, imm=64), Insn("EBREAK"),
            Insn("INVALID"), Insn("INVALID")]
        model, mem = Cpu(), Fabric()
        for index in range(32):
            code = program[index].encode() if index < len(program) else 0
            yield 1, code | (index << 32) | (1 << 37), 0
        for _ in range(200):
            insn = program[model.pc // 4]
            req = model.request(insn)
            if req is None:
                raise ValueError("firmware used a misaligned address")
            data, ready, bus_trace = mem.step(req)
            trace = model.step(insn, data, ready)
            yield 0, 0, pack((trace, 144), (bus_trace, 99))
            if model.halted:
                break
        if not (model.halted and model.pc == 64 and mem.timer > 120 and mem.misses == 3 and mem.hits >= 1
                and mem.gpio == model.rf[7] == n*(n+1)//2):
            raise ValueError("SoC firmware postconditions not satisfied")


SUITES = [t1, t2, t3, t4, t5, t6, t7]


def generate(target):
    target.mkdir(parents=True, exist_ok=True)
    for oracle in SUITES:
        name = oracle.__name__
        rows = list(oracle())
        if not rows or len(rows) > 4096:
            raise ValueError("vector count out of range")
        for rst, stimulus, observed in rows:
            pack((rst, 1), (stimulus, 128), (observed, 256))
        with (target / f"{name}.in").open("wb") as file:
            file.writelines(f"{r} {x:032x}\n".encode("ascii") for r, x, _ in rows)
        with (target / f"{name}.out").open("wb") as file:
            file.writelines(f"{y:064x}\n".encode("ascii") for _, _, y in rows)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("target", type=Path)
    generate(parser.parse_args().target)
