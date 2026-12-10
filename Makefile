# Build the C64 examples from Wolin sources.
#
#   make            build every examples/*.kt into examples/*.prg
#   make clean      remove the built .prg files
#
# A new examples/*.kt is picked up automatically: the program list comes
# from the wildcard below, so no edit is needed when an example is added.
#
# The compiler is built by Gradle on first use and rebuilt whenever a
# compiler source changes. The CLI needs the runtime classpath, which the
# Gradle `printClasspath` task prints.

GRADLE := ./gradlew
MAIN := pl.qus.wolin.driver.MainKt
STDLIB := stdlib/c64/kernal.kt stdlib/c64/petscii.kt stdlib/c64/vic.kt stdlib/c64/cia.kt stdlib/wolin/screen.kt stdlib/wolin/mem.kt stdlib/wolin/input.kt stdlib/wolin/string.kt stdlib/wolin/channel.kt stdlib/wolin/file.kt stdlib/util/json.kt stdlib/c64/dos.kt stdlib/util/meatloaf.kt
HIRES_STDLIB := stdlib/c64/hires_tables.kt stdlib/c64/hires.kt
COMPILER_SRC := $(wildcard build.gradle.kts settings.gradle.kts gradle.properties) \
                $(shell find src/main -type f 2>/dev/null)
SOURCES := $(wildcard examples/*.kt)
PROGRAMS := $(SOURCES:.kt=.prg)
REGULAR_PROGRAMS := $(filter-out examples/hires.prg examples/reu_heap.prg examples/heap.prg examples/own.prg examples/safe_pointers.prg,$(PROGRAMS))

.DEFAULT_GOAL := all
.PHONY: all clean

all: $(PROGRAMS) examples/pinball.prg

# Every example links the same stdlib files. The compiler sources are a
# prerequisite, so a compiler change relinks the programs.
$(REGULAR_PROGRAMS): examples/%.prg: examples/%.kt $(STDLIB) $(COMPILER_SRC)
	$(GRADLE) -q compileKotlin
	java -cp "$$($(GRADLE) -q printClasspath)" $(MAIN) $(STDLIB) $< -o $@

# The hires example uses its own memory map and library. This explicit rule
# wins over the pattern rule above.
examples/hires.prg: examples/hires.kt $(HIRES_STDLIB) $(COMPILER_SRC)
	$(GRADLE) -q compileKotlin
	java -cp "$$($(GRADLE) -q printClasspath)" $(MAIN) --hires $(HIRES_STDLIB) $< -o $@

REU_HEAP_STDLIB := $(STDLIB) stdlib/c64/reu.kt stdlib/wolin/reu_heap.kt
examples/reu_heap.prg: examples/reu_heap.kt $(REU_HEAP_STDLIB) $(COMPILER_SRC)
	$(GRADLE) -q compileKotlin
	java -cp "$$($(GRADLE) -q printClasspath)" $(MAIN) $(REU_HEAP_STDLIB) $< -o $@

# The C64 RAM heap example links the allocator and its closure runtime.
HEAP_STDLIB := $(STDLIB) stdlib/wolin/heap.kt
examples/heap.prg: examples/heap.kt $(HEAP_STDLIB) $(COMPILER_SRC)
	$(GRADLE) -q compileKotlin
	java -cp "$$($(GRADLE) -q printClasspath)" $(MAIN) $(HEAP_STDLIB) $< -o $@

# The owning-pointer example links the heap allocator (Drop lives there).
OWN_STDLIB := $(STDLIB) stdlib/wolin/heap.kt
examples/own.prg: examples/own.kt $(OWN_STDLIB) $(COMPILER_SRC)
	$(GRADLE) -q compileKotlin
	java -cp "$$($(GRADLE) -q printClasspath)" $(MAIN) $(OWN_STDLIB) $< -o $@

# The safe-pointer example links both heaps: C64 RAM for `own` and REU for
# scoped borrows.
SAFE_POINTERS_STDLIB := $(STDLIB) stdlib/c64/reu.kt stdlib/wolin/reu_heap.kt stdlib/wolin/heap.kt
examples/safe_pointers.prg: examples/safe_pointers.kt $(SAFE_POINTERS_STDLIB) $(COMPILER_SRC)
	$(GRADLE) -q compileKotlin
	java -cp "$$($(GRADLE) -q printClasspath)" $(MAIN) $(SAFE_POINTERS_STDLIB) $< -o $@

# Float engine disabled (was: ... stdlib/wolin/math_float.kt)
PINBALL_STDLIB := $(STDLIB) stdlib/c64/sid.kt stdlib/c64/ultimate.kt stdlib/c64/reu.kt stdlib/wolin/math_int.kt
PINBALL_SRC := $(wildcard examples/pinball/*.kt)
# Generated tables/charsets are incbin'd by assets.kt; rebuild when they change.
PINBALL_ASSETS := $(wildcard examples/pinball/*.bin) examples/pinball/gen_assets.py

examples/pinball.prg: $(PINBALL_SRC) $(PINBALL_ASSETS) $(PINBALL_STDLIB) stdlib/link/c64-pinball.ld $(COMPILER_SRC)
	$(GRADLE) -q compileKotlin
	java -cp "$$($(GRADLE) -q printClasspath)" $(MAIN) -T stdlib/link/c64-pinball.ld $(PINBALL_STDLIB) $(PINBALL_SRC) -o $@

clean:
	rm -f examples/*.prg examples/*.prg.map
