# Wolin C64 / Low-Level Hardware Audit

Audit of Wolin's current language surface, semantic checker, and LLVM-IR emitter for gaps that hinder low-level, close-to-hardware Commodore 64 (6502/6510) programming.

This document complements [TODO.md](TODO.md): `TODO.md` tracks Kotlin-parity features (trait hierarchy, downcasting, generics, exceptions, classes, closures), whereas this audit focuses on **correctness hazards, hardware register access, CPU/ROM interop, memory layout, and bit-level ergonomics**.

---

## Status

All findings from this audit (Items 1–18) have been implemented.
