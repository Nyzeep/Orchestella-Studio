# A private Android host sample + real Wayland host compositor for wlclient.
# Neither the broker nor the interpreter links it.
add_library(orchestella_wlshm SHARED "${CMAKE_CURRENT_LIST_DIR}/wlshm.cpp")
target_compile_options(orchestella_wlshm PRIVATE -Wall -Wextra -Werror -fvisibility=hidden
    -fno-rtti -fno-exceptions -mbranch-protection=standard -fstack-protector-strong)
target_link_options(orchestella_wlshm PRIVATE -Wl,-z,max-page-size=16384)
target_link_libraries(orchestella_wlshm PRIVATE android jnigraphics m)
