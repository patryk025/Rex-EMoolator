// The Newton module of physhost.
//
// Newton.dll (1.x, the engine behind the INERTIA object) is a plain C library:
// cdecl functions on opaque pointers. The module lets the caller invoke those
// functions by name, keeps the callbacks the library needs, and prints what
// the bodies and contacts are doing.
//
// Protocol: one command per stdin line, one reply on stdout.
//
//   [<name> =] <NewtonFunction> <args...>
//                        call the function. A returned pointer or id is kept
//                        under <name> and can be given wherever a pointer or
//                        an int is expected. Vectors and matrices are written
//                        out as their 3 or 16 numbers; "null" is a null
//                        pointer; a callback is "host" (the one of this module)
//                        or "null". Output parameters are not given.
//                                    -> RES [<value>] [<outputs>] | ERR <why>
//                        NewtonCreate takes no arguments here.
//   SIGS                 the functions known and their parameters
//   <name> = HULL <world> <n> <x y z>...
//                        NewtonCreateConvexHull over n points       -> RES
//   FACE <tree> <attribute> <n> <x y z>...
//                        NewtonTreeCollisionAddFace                  -> RES
//   GRAVITY <x> <y> <z>  acceleration the force callback applies     -> OK
//   FORCE <body> <x> <y> <z>, TORQUE <body> <x> <y> <z>
//                        force and torque the callback adds on every step,
//                        until changed                               -> OK
//   NOGRAVITY <body> <0|1>                                           -> OK
//   [<name> =] PLANE2D <body>
//                        the joint Inertia.dll puts on every dynamic body to
//                        keep it in the Z = 0 plane, turning around Z only
//                                    -> RES
//   UPDATE <world> <dt> [<n>]
//                        n times NewtonUpdate(world, dt)             -> OK
//   TICK <world> <seconds>
//                        a frame as Inertia.dll runs it: the time is added to
//                        an accumulator and NewtonUpdate(world, 1/60) runs
//                        while more than 1/60 s is left   -> OK <steps>
//   BODY <body>          -> BODY <name> mass <m Ixx Iyy Izz> matrix <16>
//                           vel <3> omega <3> force <3> torque <3> active <a>
//   CONTACTS             contacts the material callbacks saw since the last
//                        UPDATE or TICK command
//                                    -> CON <step> <bodyA> <bodyB> pos <3>
//                                       normal <3> nspeed <s> tspeed <2>
//                                       ... then END <count>
//
// Steps are counted over the whole run, from 1. Matrices are Newton's: four
// rows front, up, right, position.
//
// The callbacks. A body only moves under forces set from its force-and-torque
// callback, so a script gives every dynamic body the module's one
// (NewtonBodySetForceAndTorqueCallback <body> host). Like Inertia.dll's, it
// sets force = mass * gravity + the body's force and adds the body's torque.
// The module's contact callbacks accept every contact and record it.
//
// What Inertia.dll does with the library (Reksio i Kretes w akcji, read from
// its code): NewtonSetSolverModel 1, NewtonSetFrictionModel 1, world size
// -1000..1000 on every axis, gravity 0 -9.81 0, steps of 1/60 s; every pair of
// material groups has friction 1.0 static and 0.5 kinetic, softness 0.05 or
// 0.001 and its own elasticity; a box gets the usual m (a^2 + b^2) / 12
// moments. PLANE2D repeats its Joint2D.
#include "host.h"
#include <math.h>

// ----------------------------------------------------------------- handles

enum { MaxHandles = 1024, MaxName = 32 };
struct Handle {
    char name[MaxName];
    DWORD value;
    float force[3], torque[3];      // meaningful for bodies
    bool noGravity;
};
static Handle g_handles[MaxHandles];
static int g_handleCount;

static Handle *findHandle(const char *name)
{
    for (int i = 0; i < g_handleCount; ++i)
        if (!strcmp(g_handles[i].name, name)) return &g_handles[i];
    return 0;
}

static Handle *findValue(DWORD value)
{
    for (int i = g_handleCount - 1; i >= 0; --i)
        if (g_handles[i].value == value) return &g_handles[i];
    return 0;
}

static const char *nameOf(DWORD value)
{
    Handle *h = value ? findValue(value) : 0;
    return h ? h->name : value ? "?" : "null";
}

static bool keep(const char *name, DWORD value)
{
    Handle *h = findHandle(name);
    if (!h) {
        if (g_handleCount == MaxHandles || strlen(name) >= MaxName) return false;
        h = &g_handles[g_handleCount++];
        strcpy(h->name, name);
    }
    memset(h->force, 0, sizeof h->force + sizeof h->torque);
    h->noGravity = false;
    h->value = value;
    return true;
}

// --------------------------------------------------------------- functions

// A signature is the return type, ':' and the parameters:
//   v nothing   p pointer or handle   i int or handle   f float
//   3 / M  three / sixteen floats in       N  sixteen floats in, or null
//   S / A / O  one / three / sixteen floats out
//   Z  a pointer that is always null (takes no argument)
//   F T B P E  the host's force, transform, contact begin, contact process
//              and contact end callback ("host" or "null")
struct Function {
    const char *name, *signature;
    void *address;
};
static Function g_functions[] = {
    { "NewtonCreate", "p:ZZ" }, { "NewtonDestroy", "v:p" }, { "NewtonUpdate", "v:pf" },
    { "NewtonSetSolverModel", "v:pi" }, { "NewtonSetFrictionModel", "v:pi" },
    { "NewtonSetMinimumFrameRate", "v:pf" }, { "NewtonGetTimeStep", "f:p" },
    { "NewtonSetWorldSize", "v:p33" }, { "NewtonWorldGetVersion", "i:p" },
    { "NewtonDestroyAllBodies", "v:p" }, { "NewtonWorldFreezeBody", "v:pp" },
    { "NewtonWorldUnfreezeBody", "v:pp" },

    { "NewtonMaterialGetDefaultGroupID", "i:p" }, { "NewtonMaterialCreateGroupID", "i:p" },
    { "NewtonMaterialDestroyAllGroupID", "v:p" }, { "NewtonMaterialSetDefaultSoftness", "v:piif" },
    { "NewtonMaterialSetDefaultElasticity", "v:piif" }, { "NewtonMaterialSetDefaultCollidable", "v:piii" },
    { "NewtonMaterialSetDefaultFriction", "v:piiff" }, { "NewtonMaterialSetCollisionCallback", "v:piiZBPE" },

    { "NewtonCreateNull", "p:p" }, { "NewtonCreateBox", "p:pfffN" }, { "NewtonCreateSphere", "p:pfffN" },
    { "NewtonCreateCone", "p:pffN" }, { "NewtonCreateCapsule", "p:pffN" }, { "NewtonCreateCylinder", "p:pffN" },
    { "NewtonCreateChamferCylinder", "p:pffN" }, { "NewtonCreateTreeCollision", "p:pZ" },
    { "NewtonTreeCollisionBeginBuild", "v:p" }, { "NewtonTreeCollisionEndBuild", "v:pi" },
    { "NewtonReleaseCollision", "v:pp" }, { "NewtonCollisionCalculateAABB", "v:pMAA" },

    { "NewtonCreateBody", "p:pp" }, { "NewtonDestroyBody", "v:pp" }, { "NewtonBodySetMassMatrix", "v:pffff" },
    { "NewtonBodyGetMassMatrix", "v:pSSSS" }, { "NewtonBodyGetInvMass", "v:pSSSS" },
    { "NewtonBodySetMatrix", "v:pM" }, { "NewtonBodyGetMatrix", "v:pO" }, { "NewtonBodySetVelocity", "v:p3" },
    { "NewtonBodyGetVelocity", "v:pA" }, { "NewtonBodySetOmega", "v:p3" }, { "NewtonBodyGetOmega", "v:pA" },
    { "NewtonBodySetForce", "v:p3" }, { "NewtonBodyAddForce", "v:p3" }, { "NewtonBodySetTorque", "v:p3" },
    { "NewtonBodyAddTorque", "v:p3" }, { "NewtonBodyGetForce", "v:pA" }, { "NewtonBodyGetTorque", "v:pA" },
    { "NewtonBodySetLinearDamping", "v:pf" }, { "NewtonBodyGetLinearDamping", "f:p" },
    { "NewtonBodySetAngularDamping", "v:p3" }, { "NewtonBodyGetAngularDamping", "v:pA" },
    { "NewtonBodySetMaterialGroupID", "v:pi" }, { "NewtonBodyGetMaterialGroupID", "i:p" },
    { "NewtonBodySetAutoFreeze", "v:pi" }, { "NewtonBodyGetAutoFreeze", "i:p" },
    { "NewtonBodyGetSleepingState", "i:p" }, { "NewtonBodySetFreezeTreshold", "v:pffi" },
    { "NewtonBodyGetFreezeTreshold", "v:pSS" }, { "NewtonBodyGetAABB", "v:pAA" },
    { "NewtonBodySetCollision", "v:pp" }, { "NewtonBodySetContinuousCollisionMode", "v:pi" },
    { "NewtonBodyCoriolisForcesMode", "v:pi" }, { "NewtonBodySetJointRecursiveCollision", "v:pi" },
    { "NewtonAddBodyImpulse", "v:p33" }, { "NewtonBodySetForceAndTorqueCallback", "v:pF" },
    { "NewtonBodySetTransformCallback", "v:pT" },

    { "NewtonConstraintCreateBall", "p:p3pp" }, { "NewtonBallSetConeLimits", "v:p3ff" },
    { "NewtonBallGetJointAngle", "v:pA" }, { "NewtonBallGetJointOmega", "v:pA" },
    { "NewtonBallGetJointForce", "v:pA" }, { "NewtonConstraintCreateHinge", "p:p33pp" },
    { "NewtonHingeGetJointAngle", "f:p" }, { "NewtonHingeGetJointOmega", "f:p" },
    { "NewtonHingeGetJointForce", "v:pA" }, { "NewtonConstraintCreateSlider", "p:p33pp" },
    { "NewtonConstraintCreateUpVector", "p:p3p" }, { "NewtonDestroyJoint", "v:pp" },
    { "NewtonJointSetCollisionState", "v:pi" }, { "NewtonJointSetStiffness", "v:pf" },
    { "NewtonJointGetStiffness", "f:p" },
};
enum { FunctionCount = sizeof g_functions / sizeof g_functions[0] };

static Function *findFunction(const char *name)
{
    for (int i = 0; i < FunctionCount; ++i)
        if (!_stricmp(g_functions[i].name, name)) return g_functions[i].address ? &g_functions[i] : 0;
    return 0;
}

static void *need(const char *name)
{
    return (void *)GetProcAddress(g_lib, name);
}

// cdecl with the argument words already laid out as they go on the stack.
static DWORD invoke(void *function, DWORD *words, int count, float *real)
{
    DWORD result, bytes = count * 4;
    float st0 = 0;
    __asm {
        mov ecx, count
        mov esi, words
    next:
        test ecx, ecx
        jz ready
        dec ecx
        push dword ptr [esi + ecx * 4]
        jmp next
    ready:
        call function
        add esp, bytes
        mov result, eax
    }
    if (real) {
        __asm fstp st0
        *real = st0;
    }
    return result;
}

// ---------------------------------------------------------------- callbacks

typedef void (__cdecl *BodyVector)(void *, const float *);
typedef void (__cdecl *MassMatrix)(void *, float *, float *, float *, float *);
static BodyVector g_setForce, g_addTorque, g_getVector;
static MassMatrix g_getMass;
static float g_gravity[3];
static int g_step;

static void __cdecl forceCallback(void *body)
{
    float mass, ix, iy, iz, force[3] = { 0, 0, 0 }, torque[3] = { 0, 0, 0 };
    g_getMass(body, &mass, &ix, &iy, &iz);
    Handle *h = findValue((DWORD)body);
    if (!h || !h->noGravity)
        for (int i = 0; i < 3; ++i) force[i] = g_gravity[i] * mass;
    if (h)
        for (int i = 0; i < 3; ++i) {
            force[i] += h->force[i];
            torque[i] = h->torque[i];
        }
    g_setForce(body, force);
    g_addTorque(body, torque);
}

static void __cdecl transformCallback(void *, const float *) {}

enum { MaxContacts = 8192 };
struct Contact {
    int step;
    DWORD first, second;
    float position[3], normal[3], normalSpeed, tangentSpeed[2];
};
static Contact g_contacts[MaxContacts];
static int g_contactCount, g_contactsDropped;
static DWORD g_pair[2];
static void (__cdecl *g_contactPlace)(void *, float *, float *);
static float (__cdecl *g_contactNormalSpeed)(void *, void *);
static float (__cdecl *g_contactTangentSpeed)(void *, void *, int);

static int __cdecl contactBegin(void *, void *first, void *second)
{
    g_pair[0] = (DWORD)first;
    g_pair[1] = (DWORD)second;
    return 1;
}

static int __cdecl contactProcess(void *material, void *contact)
{
    if (g_contactCount == MaxContacts) {
        ++g_contactsDropped;
        return 1;
    }
    Contact *c = &g_contacts[g_contactCount++];
    c->step = g_step;
    c->first = g_pair[0];
    c->second = g_pair[1];
    g_contactPlace(material, c->position, c->normal);
    c->normalSpeed = g_contactNormalSpeed(material, contact);
    c->tangentSpeed[0] = g_contactTangentSpeed(material, contact, 0);
    c->tangentSpeed[1] = g_contactTangentSpeed(material, contact, 1);
    return 1;
}

static void __cdecl contactEnd(void *) {}

// ------------------------------------------------------------------ Joint2D

// Inertia.dll's Joint2D (its code at RVA 0x9990 and 0x9b20): a user joint with
// three rows between a body and the world. One linear row holds the body's
// origin on the plane through (0, 0, 0) with the normal (0, 0, 1); two angular
// rows hold the body's Z axis on that normal.
typedef void (__cdecl *GetMatrix)(void *, float *);
static GetMatrix g_getMatrix;
static void *(__cdecl *g_createUserJoint)(void *, int, void (__cdecl *)(void *), void *, void *);
static void (__cdecl *g_setJointData)(void *, void *);
static void *(__cdecl *g_getJointData)(void *);
static void (__cdecl *g_addLinearRow)(void *, const float *, const float *, const float *);
static void (__cdecl *g_addAngularRow)(void *, float, const float *);

static void cross(const float *a, const float *b, float *out)
{
    out[0] = a[1] * b[2] - a[2] * b[1];
    out[1] = a[2] * b[0] - a[0] * b[2];
    out[2] = a[0] * b[1] - a[1] * b[0];
}

static void rotate(const float *matrix, const float *v, float *out)
{
    for (int i = 0; i < 3; ++i) out[i] = v[0] * matrix[i] + v[1] * matrix[4 + i] + v[2] * matrix[8 + i];
}

static void __cdecl planeCallback(void *joint)
{
    static const float normal[3] = { 0, 0, 1 }, origin[3] = { 0, 0, 0 };
    static const float localUp[3] = { 0, 1, 0 }, localRight[3] = { -1, 0, 0 };
    float matrix[16], front[3], lateral[3], other[3];
    g_getMatrix(g_getJointData(joint), matrix);
    rotate(matrix, normal, front);                  // the body's own Z axis
    g_addLinearRow(joint, matrix + 12, origin, normal);
    cross(front, normal, lateral);
    float length = lateral[0] * lateral[0] + lateral[1] * lateral[1] + lateral[2] * lateral[2];
    if (length <= 1e-6f) {
        rotate(matrix, localUp, other);
        g_addAngularRow(joint, 0, other);
        rotate(matrix, localRight, other);
        g_addAngularRow(joint, 0, other);
        return;
    }
    length = sqrtf(length);
    for (int i = 0; i < 3; ++i) lateral[i] /= length;
    g_addAngularRow(joint, asinf(length), lateral);
    cross(lateral, normal, other);
    g_addAngularRow(joint, 0, other);
}

// ----------------------------------------------------------------- commands

enum { MaxTokens = 512 };
static char *g_tokens[MaxTokens];
static int g_tokenCount;

static bool pointerArgument(const char *text, DWORD *value)
{
    if (!strcmp(text, "null")) {
        *value = 0;
        return true;
    }
    Handle *h = findHandle(text);
    if (h) *value = h->value;
    return h != 0;
}

static void putFloats(const float *values, int count)
{
    for (int i = 0; i < count; ++i) printf(" %.9g", values[i]);
}

static void commandSigs()
{
    int count = 0;
    for (int i = 0; i < FunctionCount; ++i)
        if (g_functions[i].address) {
            printf("SIG %s %s\n", g_functions[i].name, g_functions[i].signature);
            ++count;
        }
    printf("END %d\n", count);
}

// tokens[first...] are the arguments of `function`; `result` names what it returns.
static void call(Function *function, int first, const char *result)
{
    static float inputs[8][16], outputs[8][16];
    DWORD words[16];
    int outputSize[8], outputCount = 0, inputCount = 0, used = 0, next = first;
    const char *error = 0;
    for (const char *p = function->signature + 2; *p && !error; ++p) {
        int size = *p == '3' ? 3 : *p == 'M' || *p == 'N' ? 16 : 0;
        if (*p == 'Z') {
            words[used++] = 0;
        } else if (*p == 'S' || *p == 'A' || *p == 'O') {
            outputSize[outputCount] = *p == 'S' ? 1 : *p == 'A' ? 3 : 16;
            words[used++] = (DWORD)outputs[outputCount++];
        } else if (next >= g_tokenCount) {
            error = "ERR too few arguments (see SIGS)";
        } else if (*p == 'N' && !strcmp(g_tokens[next], "null")) {
            words[used++] = 0;
            ++next;
        } else if (size) {
            if (next + size > g_tokenCount) {
                error = "ERR too few arguments (see SIGS)";
                break;
            }
            for (int i = 0; i < size; ++i) inputs[inputCount][i] = (float)atof(g_tokens[next++]);
            words[used++] = (DWORD)inputs[inputCount++];
        } else if (*p == 'f') {
            float value = (float)atof(g_tokens[next++]);
            memcpy(&words[used++], &value, 4);
        } else if (*p == 'p') {
            if (!pointerArgument(g_tokens[next++], &words[used++])) error = "ERR unknown name";
        } else if (*p == 'i') {
            Handle *h = findHandle(g_tokens[next]);
            words[used++] = h ? h->value : (DWORD)strtol(g_tokens[next], 0, 0);
            ++next;
        } else {
            const char *text = g_tokens[next++];
            void *callback = *p == 'F' ? (void *)forceCallback : *p == 'T' ? (void *)transformCallback
                           : *p == 'B' ? (void *)contactBegin : *p == 'P' ? (void *)contactProcess
                           : (void *)contactEnd;
            if (!strcmp(text, "host")) words[used++] = (DWORD)callback;
            else if (!strcmp(text, "null")) words[used++] = 0;
            else error = "ERR a callback is host or null";
        }
    }
    if (!error && next != g_tokenCount) error = "ERR too many arguments (see SIGS)";
    if (error) {
        puts(error);
        return;
    }
    char kind = function->signature[0];
    float real = 0;
    DWORD value = invoke(function->address, words, used, kind == 'f' ? &real : 0);
    fputs("RES", stdout);
    if (kind == 'f') printf(" %.9g", real);
    else if (kind == 'i') printf(" %ld", (long)value);
    else if (kind == 'p') printf(" %s", value ? "ok" : "null");
    for (int i = 0; i < outputCount; ++i) putFloats(outputs[i], outputSize[i]);
    putchar('\n');
    if (result && (kind == 'p' || kind == 'i') && !keep(result, value)) puts("ERR name table is full");
}

static bool floats(int first, float *out, int count)
{
    if (first + count > g_tokenCount) return false;
    for (int i = 0; i < count; ++i) out[i] = (float)atof(g_tokens[first + i]);
    return true;
}

static void commandPoints(bool hull, const char *result)
{
    static float points[MaxTokens];
    DWORD target;
    int base = hull ? 3 : 4;        // HULL world n ... / FACE tree attribute n ...
    if (g_tokenCount < base || !pointerArgument(g_tokens[1], &target)) {
        puts("ERR usage: <name> = HULL <world> <n> <x y z>... | FACE <tree> <attribute> <n> <x y z>...");
        return;
    }
    int count = atoi(g_tokens[base - 1]);
    if (count < 3 || !floats(base, points, count * 3) || base + count * 3 != g_tokenCount) {
        puts("ERR the points do not match their count");
        return;
    }
    if (hull) {
        DWORD words[5] = { target, (DWORD)count, (DWORD)points, 12, 0 };
        DWORD value = invoke(need("NewtonCreateConvexHull"), words, 5, 0);
        printf("RES %s\n", value ? "ok" : "null");
        if (result) keep(result, value);
    } else {
        DWORD words[5] = { target, (DWORD)count, (DWORD)points, 12, (DWORD)atoi(g_tokens[2]) };
        invoke(need("NewtonTreeCollisionAddFace"), words, 5, 0);
        puts("RES");
    }
}

static void commandBodyVector(int which)
{
    Handle *h = g_tokenCount == 5 ? findHandle(g_tokens[1]) : 0;
    if (!h) {
        puts("ERR usage: FORCE|TORQUE <body> <x> <y> <z>");
        return;
    }
    floats(2, which ? h->torque : h->force, 3);
    puts("OK");
}

static void update(DWORD world, float dt)
{
    DWORD words[2] = { world };
    memcpy(&words[1], &dt, 4);
    ++g_step;
    invoke(need("NewtonUpdate"), words, 2, 0);
}

static void commandUpdate(bool tick)
{
    static float accumulator;
    DWORD world;
    if (g_tokenCount < 3 || !pointerArgument(g_tokens[1], &world) || !world) {
        puts("ERR usage: UPDATE <world> <dt> [<n>] | TICK <world> <seconds>");
        return;
    }
    g_contactCount = g_contactsDropped = 0;
    if (!tick) {
        for (int n = g_tokenCount > 3 ? atoi(g_tokens[3]) : 1; n > 0; --n) update(world, (float)atof(g_tokens[2]));
        puts("OK");
        return;
    }
    const float step = 0.016666668f;
    int steps = 0;
    for (accumulator += (float)atof(g_tokens[2]); accumulator > step; accumulator -= step, ++steps) update(world, step);
    printf("OK %d\n", steps);
}

static void commandBody()
{
    Handle *h = g_tokenCount == 2 ? findHandle(g_tokens[1]) : 0;
    if (!h || !h->value) {
        puts("ERR usage: BODY <body>");
        return;
    }
    void *body = (void *)h->value;
    float mass[4], matrix[16], v[3];
    g_getMass(body, &mass[0], &mass[1], &mass[2], &mass[3]);
    g_getMatrix(body, matrix);
    printf("BODY %s mass", h->name);
    putFloats(mass, 4);
    fputs(" matrix", stdout);
    putFloats(matrix, 16);
    static const char *const names[] = { "Velocity", "Omega", "Force", "Torque" };
    static const char *const labels[] = { " vel", " omega", " force", " torque" };
    for (int i = 0; i < 4; ++i) {
        char name[64];
        sprintf(name, "NewtonBodyGet%s", names[i]);
        ((void (__cdecl *)(void *, float *))need(name))(body, v);
        fputs(labels[i], stdout);
        putFloats(v, 3);
    }
    printf(" active %d\n", ((int (__cdecl *)(void *))need("NewtonBodyGetSleepingState"))(body));
}

static void commandContacts()
{
    for (int i = 0; i < g_contactCount; ++i) {
        Contact *c = &g_contacts[i];
        printf("CON %d %s %s pos", c->step, nameOf(c->first), nameOf(c->second));
        putFloats(c->position, 3);
        fputs(" normal", stdout);
        putFloats(c->normal, 3);
        printf(" nspeed %.9g tspeed", c->normalSpeed);
        putFloats(c->tangentSpeed, 2);
        putchar('\n');
    }
    if (g_contactsDropped) printf("END %d +%d dropped\n", g_contactCount, g_contactsDropped);
    else printf("END %d\n", g_contactCount);
}

static void commandPlane(const char *result)
{
    Handle *body = g_tokenCount == 2 ? findHandle(g_tokens[1]) : 0;
    if (!body || !body->value) {
        puts("ERR usage: [<name> =] PLANE2D <body>");
        return;
    }
    void *world = ((void *(__cdecl *)(void *))need("NewtonBodyGetWorld"))((void *)body->value);
    void *joint = g_createUserJoint(world, 3, planeCallback, (void *)body->value, 0);
    if (joint) g_setJointData(joint, (void *)body->value);
    printf("RES %s\n", joint ? "ok" : "null");
    if (result) keep(result, (DWORD)joint);
}

static void command(const char *result)
{
    const char *command = g_tokens[0];
    Function *function;
    if (!strcmp(command, "SIGS")) commandSigs();
    else if (!strcmp(command, "HULL")) commandPoints(true, result);
    else if (!strcmp(command, "FACE")) commandPoints(false, 0);
    else if (!strcmp(command, "GRAVITY")) puts(g_tokenCount == 4 && floats(1, g_gravity, 3) ? "OK" : "ERR usage: GRAVITY <x> <y> <z>");
    else if (!strcmp(command, "FORCE")) commandBodyVector(0);
    else if (!strcmp(command, "TORQUE")) commandBodyVector(1);
    else if (!strcmp(command, "NOGRAVITY")) {
        Handle *h = g_tokenCount == 3 ? findHandle(g_tokens[1]) : 0;
        if (h) h->noGravity = atoi(g_tokens[2]) != 0;
        puts(h ? "OK" : "ERR usage: NOGRAVITY <body> <0|1>");
    }
    else if (!strcmp(command, "PLANE2D")) commandPlane(result);
    else if (!strcmp(command, "UPDATE")) commandUpdate(false);
    else if (!strcmp(command, "TICK")) commandUpdate(true);
    else if (!strcmp(command, "BODY")) commandBody();
    else if (!strcmp(command, "CONTACTS")) commandContacts();
    else if ((function = findFunction(command)) != 0) call(function, 1, result);
    else puts("ERR unknown command");
}

static void run(char *line)
{
    g_tokenCount = 0;
    for (char *token = strtok(line, " \t"); token && g_tokenCount < MaxTokens; token = strtok(0, " \t"))
        g_tokens[g_tokenCount++] = token;
    if (!g_tokenCount) {
        puts("ERR unknown command");
        return;
    }
    const char *result = 0;
    if (g_tokenCount >= 3 && !strcmp(g_tokens[1], "=")) {
        result = g_tokens[0];
        g_tokenCount -= 2;
        memmove(g_tokens, g_tokens + 2, g_tokenCount * sizeof g_tokens[0]);
    }
    command(result);
}

static bool accepts()
{
    return need("NewtonCreate") != 0;
}

static bool start()
{
    for (int i = 0; i < FunctionCount; ++i) g_functions[i].address = need(g_functions[i].name);
    g_setForce = (BodyVector)need("NewtonBodySetForce");
    g_addTorque = (BodyVector)need("NewtonBodyAddTorque");
    g_getMass = (MassMatrix)need("NewtonBodyGetMassMatrix");
    g_getMatrix = (GetMatrix)need("NewtonBodyGetMatrix");
    g_contactPlace = (void (__cdecl *)(void *, float *, float *))need("NewtonMaterialGetContactPositionAndNormal");
    g_contactNormalSpeed = (float (__cdecl *)(void *, void *))need("NewtonMaterialGetContactNormalSpeed");
    g_contactTangentSpeed = (float (__cdecl *)(void *, void *, int))need("NewtonMaterialGetContactTangentSpeed");
    g_createUserJoint = (void *(__cdecl *)(void *, int, void (__cdecl *)(void *), void *, void *))need("NewtonConstraintCreateUserJoint");
    g_setJointData = (void (__cdecl *)(void *, void *))need("NewtonJointSetUserData");
    g_getJointData = (void *(__cdecl *)(void *))need("NewtonJointGetUserData");
    g_addLinearRow = (void (__cdecl *)(void *, const float *, const float *, const float *))need("NewtonUserJointAddLinearRow");
    g_addAngularRow = (void (__cdecl *)(void *, float, const float *))need("NewtonUserJointAddAngularRow");
    if (!g_setForce || !g_addTorque || !g_getMass || !g_getMatrix || !g_contactPlace || !g_contactNormalSpeed
        || !g_contactTangentSpeed || !g_createUserJoint || !g_setJointData || !g_getJointData || !g_addLinearRow
        || !g_addAngularRow) {
        puts("ERR the library lacks functions the Newton module needs");
        return false;
    }
    IMAGE_NT_HEADERS *nt = (IMAGE_NT_HEADERS *)((BYTE *)g_lib + ((IMAGE_DOS_HEADER *)g_lib)->e_lfanew);
    printf("READY newton %08lx %08lx\n", nt->FileHeader.TimeDateStamp, nt->OptionalHeader.SizeOfImage);
    return true;
}

extern const Module g_newtonModule = { "newton", accepts, start, run };
