// What physhost and its library modules share.
#pragma once
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

extern HMODULE g_lib;           // the library being driven

// One kind of physics library. physhost owns the process, the command loop and
// the crash reports; a module knows how to talk to its library.
struct Module {
    const char *name;
    bool (*accepts)();          // is g_lib this module's library
    bool (*start)();            // prepare it and print "READY <name> ...", or "ERR <why>" and false
    void (*run)(char *line);    // one command; the reply goes to stdout
};

extern const Module g_sekaiModule;      // sekai.cpp: Sekai.dll, the ODE wrapper behind WORLD
extern const Module g_newtonModule;     // newton.cpp: Newton.dll, the engine behind INERTIA
