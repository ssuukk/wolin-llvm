## PETSCII

A source string or character literal is mapped to PETSCII at compile time,
through the 64tass Unicode → PETSCII table. The case is inverted on the way:
an uppercase letter becomes the PETSCII high range ($C1–$DA), a lowercase
letter the low range ($41–$5A). The box-drawing, block, suit and symbol
characters have their PETSCII slots too, so a source frame like

```wtk
print("┌───────┐")
```

reaches the screen as PETSCII $B0 $C0 $C0 $C0 $C0 $C0 $C0 $C0 $AE.

The case inversion is undone by the KERNAL: CHROUT maps PETSCII onto the
screen codes, and PETSCII $41 (a lowercase 'a') becomes screen code
$41 (an uppercase 'A'). The two cancel, so the text reads on screen with
the case it was written in.

Screen RAM holds **screen codes**, not PETSCII: the VIC-II indexes the
character ROM by the screen code, and the two differ. `chrout` does the
conversion; a program that writes screen RAM directly has to do it too,
which `wolin.screenCode` (`stdlib/util/screen_code.kt`) does for direct
screen-RAM writes. `wolin.printAt` uses CHROUT instead, so the KERNAL does
the conversion:

| PETSCII | screen code |
|---------|-------------|
| $20–$3F | $20–$3F |
| $40–$5F | $00–$1F |
| $60–$7F | $40–$5F |
| $80–$9F | $C0–$DF |
| $A0–$BF | $60–$7F |
| $C0–$FE | $40–$5F |
| $FF | $5E |

The table was measured on a C64: every PETSCII byte was sent through
CHROUT and the resulting screen RAM read back.
