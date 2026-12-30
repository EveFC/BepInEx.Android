# Preserve local functions and DWARF until build-native.sh splits the release ELF.
# Leave Dobby's release optimizations and logging settings intact.
function(keep_dobby_symbols)
    get_target_property(flags dobby LINK_FLAGS)
    string(REPLACE "-Wl,-x -Wl,-S" "" flags "${flags}")
    set_target_properties(dobby PROPERTIES LINK_FLAGS "${flags}")
endfunction()

cmake_language(DEFER CALL keep_dobby_symbols)
