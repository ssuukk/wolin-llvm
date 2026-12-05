# Wolin C64 / Low-Level Hardware Audit

Audit of Wolin's current language surface, semantic checker, and LLVM-IR emitter for gaps that hinder low-level, close-to-hardware Commodore 64 (6502/6510) programming.

This document complements [TODO.md](TODO.md): `TODO.md` tracks Kotlin-parity features (trait hierarchy, downcasting, generics, exceptions, classes, closures), whereas this audit focuses on **correctness hazards, hardware register access, CPU/ROM interop, memory layout, and bit-level ergonomics**.

---

## Implementation Roadmap (Prioritized)

### Phase 3 — Finish Constant Expressions & Loops
1. **`for` loops** (Item 18).

---

## Detailed Findings

### 3. Constant Expressions and Loops

#### 18. No `for` loop for tight hardware/screen loops
- **Current state:** `for` loops are rejected (`AstBuilder.kt:796`).
- **C64 impact:** Every hardware fill/copy loop (40 columns, 25 rows, 8 sprites, 256-byte pages—where `while (i <= 255)` on `ubyte` is an easy infinite-loop bug) must be written manually with `while`.
- **Implementation notes:** Implement counted `for (i in a..b)` / `for (i in a until b)` / `downTo` / `step` with safe inclusive end-bound handling on `ubyte` (`255`) and `uword` (`65535`).
