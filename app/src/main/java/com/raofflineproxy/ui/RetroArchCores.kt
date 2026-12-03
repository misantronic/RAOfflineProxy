package com.raofflineproxy.ui

// The most used achievement cores per console, so they work before RetroArch has created their
// folder. Any other core is covered once it has a config or remap folder.
// Names are the core's library name, which RetroArch uses for the override folder.
internal val RETROARCH_POPULAR_CORES = listOf(
    "FCEUmm", "Nestopia",
    "Snes9x",
    "Gambatte", "mGBA",
    "Genesis Plus GX", "PicoDrive",
    "Mupen64Plus-Next",
    "SwanStation", "PCSX-ReARMed",
    "PPSSPP",
    "Beetle PCE Fast", "Beetle PCE", "Beetle PC-FX",
    "Beetle NeoPop", "Beetle WonderSwan", "Beetle VB",
    "Beetle Saturn", "Flycast",
    "melonDS DS", "DeSmuME",
    "FinalBurn Neo", "MAME 2003-Plus",
    "Stella", "ProSystem", "Handy", "Virtual Jaguar",
    "Opera", "NeoCD", "PokeMini", "blueMSX"
)
