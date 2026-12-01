FreeHarmonyPrint
Copyright (C) 2026 FreeHarmonyPrint contributors

This program is free software: you can redistribute it and/or modify it under
the terms of the GNU General Public License as published by the Free Software
Foundation, either version 2 of the License, or (at your option) any later
version.

This program includes a Kotlin implementation of the Brother/ Lenovo
host-based raster print protocol. The protocol structure and compression
algorithm were derived from the independently developed brlaser project:

  brlaser - Brother laser printer driver
  Copyright (C) 2013 Peter De Wachter
  https://github.com/pdewacht/brlaser
  License: GPL-2.0-or-later

brlaser is a CUPS driver; this project does not link or copy CUPS code. It
reimplements the PJL/PCL framing, differential line compression and block
buffering in Kotlin for Android / HarmonyOS (via 卓易通).

No code from PrintHand or any other proprietary application is used.
