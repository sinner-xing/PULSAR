ENTRY(weightedFeature)
FeatureJacbian = 0x16c304;
SECTIONS {
    . = 0x605bb0;
    .weight : { *(.weight) *(.text*) *(.rodata*) }
    /DISCARD/ : { *(.comment) *(.note*) *(.eh_frame*) *(.llvm*) }
}
ASSERT(weightedFeature == 0x605bb0, "unexpected weight entry")
