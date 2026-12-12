cmake_minimum_required(VERSION 3.21)
project(clipbridge LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_AUTOMOC ON)
set(CMAKE_AUTORCC ON)
if(NOT CMAKE_BUILD_TYPE)
  set(CMAKE_BUILD_TYPE Release)
endif()

find_package(Qt6 REQUIRED COMPONENTS Core Gui Network Qml Quick QuickControls2 DBus Test)

# Everything but main.cpp, shared by the app and the tests, so each source
# compiles once and a new file in src/ needs no line here.
file(GLOB clipbridge_sources CONFIGURE_DEPENDS src/*.cpp src/*.h)
list(REMOVE_ITEM clipbridge_sources ${CMAKE_SOURCE_DIR}/src/main.cpp)
add_library(clipbridge_core STATIC ${clipbridge_sources})
target_include_directories(clipbridge_core PUBLIC src)
target_link_libraries(clipbridge_core PUBLIC
  Qt6::Core Qt6::Gui Qt6::Network Qt6::Qml Qt6::Quick Qt6::QuickControls2 Qt6::DBus)
target_compile_options(clipbridge_core PUBLIC -Wall -Wextra)

add_executable(clipbridge src/main.cpp src/resources.qrc)
target_link_libraries(clipbridge PRIVATE clipbridge_core)

# The tests load the real Main.qml, so they carry the resources too.
enable_testing()
add_executable(clipbridge_tests tests/clipbridge_tests.cpp src/resources.qrc)
target_link_libraries(clipbridge_tests PRIVATE clipbridge_core Qt6::Test)
add_test(NAME clipbridge_tests COMMAND clipbridge_tests)
set_tests_properties(clipbridge_tests PROPERTIES ENVIRONMENT QT_QPA_PLATFORM=offscreen)

# `cmake --install build --prefix ~/.local` puts the app in the launcher
# before it is packaged; a package installs the same files under /usr.
include(GNUInstallDirs)
install(TARGETS clipbridge RUNTIME DESTINATION ${CMAKE_INSTALL_BINDIR})
install(FILES share/clipbridge.desktop DESTINATION ${CMAKE_INSTALL_DATADIR}/applications)
install(FILES share/clipbridge.svg DESTINATION ${CMAKE_INSTALL_DATADIR}/icons/hicolor/scalable/apps)
install(FILES ../LICENSE DESTINATION ${CMAKE_INSTALL_DATADIR}/licenses/clipbridge)
