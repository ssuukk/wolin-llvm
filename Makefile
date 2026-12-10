# Build the C64 examples from Wolin sources.
#
#   make            build every examples/*.wtk into examples/*.prg
#   make clean      remove the built .prg files
#
# A new examples/*.wtk is picked up automatically: the program list comes
# from the wildcard below, so no edit is needed when an example is added.
#
# The compiler is built by Gradle on first use and rebuilt whenever a
# compiler source changes. The CLI needs the runtime classpath, which the
# Gradle `printClasspath` task prints.

GRADLE := ./gradlew
MAIN := pl.qus.wolin.driver.MainKt
STDLIB := stdlib/c64/kernal.wtk stdlib/c64/petscii.wtk stdlib/c64/vic.wtk stdlib/c64/cia.wtk stdlib/wolin/screen.wtk stdlib/wolin/mem.wtk stdlib/wolin/input.wtk stdlib/wolin/string.wtk stdlib/wolin/io.wtk stdlib/util/json.wtk stdlib/c64/dos.wtk stdlib/util/meatloaf.wtk
HIRES_STDLIB := stdlib/c64/hires_tables.wtk stdlib/c64/hires.wtk
COMPILER_SRC := $(wildcard build.gradle.kts settings.gradle.kts gradle.properties) \
                $(shell find src/main -type f 2>/dev/null)
SOURCES := $(wildcard examples/*.wtk)
PROGRAMS := $(SOURCES:.wtk=.prg)
REGULAR_PROGRAMS := $(filter-out examples/hires.prg examples/reu_heap.prg examples/heap.prg examples/own.prg examples/safe_pointers.prg,$(PROGRAMS))

.DEFAULT_GOAL := all
.PHONY: all clean

all: $(PROGRAMS) examples/pinball.prg

# Every example links the same stdlib files. The compiler sources are a
# prerequisite, so a compiler change relinks the programs.
$(REGULAR_PROGRAMS): examples/%.prg: examples/%.wtk $(STDLIB) $(COMPILER_SRC)
	$(GRADLE) -q compileKotlin
	java -cp "$$($(GRADLE) -q printClasspath)" $(MAIN) $(STDLIB) $< -o $@

# The hires example uses its own memory map and library. This explicit rule
# wins over the pattern rule above.
examples/hires.prg: examples/hires.wtk $(HIRES_STDLIB) $(COMPILER_SRC)
	$(GRADLE) -q compileKotlin
	java -cp "$$($(GRADLE) -q printClasspath)" $(MAIN) --hires $(HIRES_STDLIB) $< -o $@

REU_HEAP_STDLIB := $(STDLIB) stdlib/c64/reu.wtk stdlib/wolin/reu_heap.wtk
examples/reu_heap.prg: examples/reu_heap.wtk $(REU_HEAP_STDLIB) $(COMPILER_SRC)
	$(GRADLE) -q compileKotlin
	java -cp "$$($(GRADLE) -q printClasspath)" $(MAIN) $(REU_HEAP_STDLIB) $< -o $@

# The C64 RAM heap example links the allocator and its closure runtime.
HEAP_STDLIB := $(STDLIB) stdlib/wolin/heap.wtk
examples/heap.prg: examples/heap.wtk $(HEAP_STDLIB) $(COMPILER_SRC)
	$(GRADLE) -q compileKotlin
	java -cp "$$($(GRADLE) -q printClasspath)" $(MAIN) $(HEAP_STDLIB) $< -o $@

# The owning-pointer example links the heap allocator (Drop lives there).
OWN_STDLIB := $(STDLIB) stdlib/wolin/heap.wtk
examples/own.prg: examples/own.wtk $(OWN_STDLIB) $(COMPILER_SRC)
	$(GRADLE) -q compileKotlin
	java -cp "$$($(GRADLE) -q printClasspath)" $(MAIN) $(OWN_STDLIB) $< -o $@

# The safe-pointer example links both heaps: C64 RAM for `own` and REU for
# scoped borrows.
SAFE_POINTERS_STDLIB := $(STDLIB) stdlib/c64/reu.wtk stdlib/wolin/reu_heap.wtk stdlib/wolin/heap.wtk
examples/safe_pointers.prg: examples/safe_pointers.wtk $(SAFE_POINTERS_STDLIB) $(COMPILER_SRC)
	$(GRADLE) -q compileKotlin
	java -cp "$$($(GRADLE) -q printClasspath)" $(MAIN) $(SAFE_POINTERS_STDLIB) $< -o $@

# Float engine disabled (was: ... stdlib/wolin/math_float.wtk)
PINBALL_STDLIB := $(STDLIB) stdlib/c64/sid.wtk stdlib/c64/ultimate.wtk stdlib/c64/reu.wtk stdlib/wolin/math_int.wtk
PINBALL_SRC := $(wildcard examples/pinball/*.wtk)
# Generated tables/charsets are incbin'd by assets.wtk; rebuild when they change.
PINBALL_ASSETS := $(wildcard examples/pinball/*.bin) examples/pinball/gen_assets.py

examples/pinball.prg: $(PINBALL_SRC) $(PINBALL_ASSETS) $(PINBALL_STDLIB) stdlib/link/c64-pinball.ld $(COMPILER_SRC)
	$(GRADLE) -q compileKotlin
	java -cp "$$($(GRADLE) -q printClasspath)" $(MAIN) -T stdlib/link/c64-pinball.ld $(PINBALL_STDLIB) $(PINBALL_SRC) -o $@

clean:
	rm -f examples/*.prg examples/*.prg.map
