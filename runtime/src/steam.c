/*
 * steam.c - offline Steamworks (steam_api.dll) layer for the owner's own Steam copy.
 *
 * The Steam edition of Trackmania Turbo ships the same TrackmaniaTurbo.exe as
 * the Ubisoft Connect edition, with SteamAppId=375900 (and UPlayAppId=2024) in
 * Nadeo.ini. When SteamAppId is non-zero, CSystemSteam::Steam_Init (0x00779080)
 * calls SteamAPI_Init() and SteamAPI_IsSteamRunning(), and exits with
 * "Your need to launch this game from steam." if either returns 0.
 *
 * On Android there is no Steam desktop client, and the game runs offline. Just
 * like uplay.c for Ubisoft Connect, this reproduces Steam's offline mode for
 * the user's own local copy: SteamAPI_Init succeeds, CSteamAPIContext::Init
 * receives valid guest vtable objects for SteamClient017 and its child
 * interfaces (ISteamUser019, ISteamFriends015, ISteamApps008,
 * ISteamRemoteStorage013, ...), and online/cloud/overlay features report
 * offline/empty. Nothing contacts any server.
 *
 * Calling conventions (x86-32):
 *   - steam_api.dll C exports are __cdecl (caller cleans stack: RETC).
 *   - C++ ISteam* interface methods are MSVC __thiscall (this in g_ecx,
 *     arguments at ARG(0).., callee cleans stack: RET / RET64).
 */
#define _GNU_SOURCE
#include "tmrt.h"
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define STEAM_OFFLINE_PLAYER "Player"
#define STEAM_OFFLINE_ID     0x0110000100000001ULL  /* individual public account */
#define STEAM_TMTURBO_APPID  375900u

static pthread_mutex_t g_steam_mu = PTHREAD_MUTEX_INITIALIZER;
static int g_steam_objects_ready = 0;

static uint32_t g_obj_client = 0;
static uint32_t g_obj_user = 0;
static uint32_t g_obj_friends = 0;
static uint32_t g_obj_apps = 0;
static uint32_t g_obj_remote_storage = 0;
static uint32_t g_obj_stub = 0;

static uint32_t steam_empty_str(void) {
    static uint32_t s;
    if (!s) s = tm_gstrdup("");
    return s;
}

static uint32_t steam_player_name(void) {
    static uint32_t s;
    if (!s) {
        const char *n = getenv("TM_PLAYER_NAME");
        s = tm_gstrdup(n && *n ? n : STEAM_OFFLINE_PLAYER);
    }
    return s;
}

static uint32_t steam_language(void) {
    static uint32_t s;
    if (!s) {
        const char *l = getenv("TM_LANG");
        if (!l || !*l) l = getenv("LANG");
        const char *out = "english";
        if (l) {
            if (!strncasecmp(l, "de", 2)) out = "german";
            else if (!strncasecmp(l, "fr", 2)) out = "french";
            else if (!strncasecmp(l, "es", 2)) out = "spanish";
            else if (!strncasecmp(l, "it", 2)) out = "italian";
            else if (!strncasecmp(l, "pt_BR", 5) || !strncasecmp(l, "pt-BR", 5)) out = "brazilian";
            else if (!strncasecmp(l, "pt", 2)) out = "portuguese";
            else if (!strncasecmp(l, "nl", 2)) out = "dutch";
            else if (!strncasecmp(l, "pl", 2)) out = "polish";
            else if (!strncasecmp(l, "ru", 2)) out = "russian";
            else if (!strncasecmp(l, "ja", 2) || !strncasecmp(l, "jp", 2)) out = "japanese";
            else if (!strncasecmp(l, "ko", 2) || !strncasecmp(l, "kr", 2)) out = "koreana";
            else if (!strncasecmp(l, "cs", 2) || !strncasecmp(l, "cz", 2)) out = "czech";
            else if (!strncasecmp(l, "da", 2)) out = "danish";
            else if (!strncasecmp(l, "fi", 2)) out = "finnish";
            else if (!strncasecmp(l, "hu", 2)) out = "hungarian";
            else if (!strncasecmp(l, "nb", 2) || !strncasecmp(l, "no", 2)) out = "norwegian";
            else if (!strncasecmp(l, "bg", 2)) out = "bulgarian";
        }
        s = tm_gstrdup(out);
    }
    return s;
}

/* ---- generic __thiscall fallback stubs (for unmapped slots) ------------- */
static void st_noop_0(void) { RET(0, 0); }
static void st_noop_1(void) { RET(0, 1); }
static void st_noop_2(void) { RET(0, 2); }
static void st_noop_3(void) { RET(0, 3); }
static void st_noop_6(void) { RET(0, 6); }
static void st_noop64_1(void) { RET64(0, 1); }
static void st_noop64_2(void) { RET64(0, 2); }
static void st_noop64_3(void) { RET64(0, 3); }
static void st_noop64_8(void) { RET64(0, 8); }

/* ---- ISteamClient017 (__thiscall) --------------------------------------- */
static void sc_GetISteamUser(void)          { RET(g_obj_user, 3); }
static void sc_GetISteamFriends(void)       { RET(g_obj_friends, 3); }
static void sc_GetISteamUtils(void)         { RET(g_obj_stub, 2); }   /* (HSteamPipe, pchVersion) */
static void sc_GetISteamApps(void)          { RET(g_obj_apps, 3); }
static void sc_GetISteamRemoteStorage(void) { RET(g_obj_remote_storage, 3); }
static void sc_GetISteamStub3(void)         { RET(g_obj_stub, 3); }

/* ---- ISteamUser019 (__thiscall) ----------------------------------------- */
static void su_GetHSteamUser(void) { RET(1, 0); }
static void su_BLoggedOn(void)     { RET(0, 0); }   /* offline */
static void su_GetSteamID(void) {
    /* MSVC __thiscall struct-return (CSteamID is 8 bytes, passed via hidden sret ARG(0)). */
    uint32_t out = ARGP(0);
    if (out) {
        wr32(out + 0, (uint32_t)(STEAM_OFFLINE_ID & 0xFFFFFFFFu));
        wr32(out + 4, (uint32_t)(STEAM_OFFLINE_ID >> 32));
    }
    RET(out, 1);
}
static void su_GetAuthSessionTicket(void) {
    /* (void *pTicket, int cbMaxTicket, uint32 *pcbTicket) -> k_HAuthTicketInvalid (0) */
    uint32_t pcb = ARGP(2);
    if (pcb) wr32(pcb, 0);
    RET(0, 3);
}
static void su_CancelAuthTicket(void) { RET(0, 1); }

/* ---- ISteamFriends015 (__thiscall) -------------------------------------- */
static void sf_GetPersonaName(void) { RET(steam_player_name(), 0); }
static void sf_GetPersonaState(void) { RET(0, 0); }   /* k_EPersonaStateOffline */
static void sf_GetFriendCount(void) { RET(0, 1); }    /* 0 friends offline */
static void sf_GetFriendByIndex(void) {
    /* (CSteamID *sret, int iFriend, int iFriendFlags) */
    uint32_t out = ARGP(0);
    if (out) { wr32(out + 0, 0); wr32(out + 4, 0); }
    RET(out, 3);
}
static void sf_GetFriendPersonaState(void) { RET(0, 2); }   /* (uint64 steamID) */
static void sf_GetFriendPersonaName(void)  { RET(steam_empty_str(), 2); }
static void sf_GetFriendRichPresence(void) { RET(steam_empty_str(), 3); }

/* ---- ISteamApps008 (__thiscall) ----------------------------------------- */
static void sa_BIsSubscribed(void)          { RET(1, 0); }
static void sa_GetCurrentGameLanguage(void) { RET(steam_language(), 0); }
static void sa_GetAvailableGameLanguages(void) { RET(steam_language(), 0); }
static void sa_BIsSubscribedApp(void) {
    uint32_t app_id = ARG(0);
    RET(app_id == STEAM_TMTURBO_APPID ? 1u : 0u, 1);
}
static void sa_BIsDlcInstalled(void)     { RET(0, 1); }
static void sa_InstallDLC(void)          { RET(0, 1); }
static void sa_MarkContentCorrupt(void)  { RET(0, 1); }

/* ---- vtable builder ----------------------------------------------------- */
typedef struct {
    int slot;
    const char *name;
    recomp_func_t fn;
} steam_vslot_t;

static uint32_t steam_make_object(const char *iface, int nslots, const steam_vslot_t *slots, int n) {
    uint32_t vt = tm_galloc(4u * (uint32_t)nslots);
    char dll[64];
    snprintf(dll, sizeof dll, "steam.%s", iface);

    tm_shim_def dflt = { dll, "noop", st_noop_0 };
    tm_register_shims(&dflt, 1);
    uint32_t noop_va = tm_import_va(dll, "noop", 0);
    for (int i = 0; i < nslots; i++) wr32(vt + 4u * (uint32_t)i, noop_va);

    for (int i = 0; i < n; i++) {
        if (slots[i].slot < 0 || slots[i].slot >= nslots) continue;
        char mname[96];
        snprintf(mname, sizeof mname, "%d_%s", slots[i].slot, slots[i].name);
        tm_shim_def d = { dll, strdup(mname), slots[i].fn };
        tm_register_shims(&d, 1);
        wr32(vt + 4u * (uint32_t)slots[i].slot, tm_import_va(dll, d.name, 0));
    }

    uint32_t obj = tm_galloc(16);
    wr32(obj + 0, vt);
    wr32(obj + 4, 0);
    wr32(obj + 8, 0);
    wr32(obj + 12, 0);
    return obj;
}

static void steam_ensure_objects(void) {
    pthread_mutex_lock(&g_steam_mu);
    if (!g_steam_objects_ready) {
        static const steam_vslot_t client_slots[] = {
            {  5, "GetISteamUser",               sc_GetISteamUser },
            {  8, "GetISteamFriends",            sc_GetISteamFriends },
            {  9, "GetISteamUtils",              sc_GetISteamUtils },
            { 10, "GetISteamMatchmaking",        sc_GetISteamStub3 },
            { 11, "GetISteamMatchmakingServers", sc_GetISteamStub3 },
            { 13, "GetISteamUserStats",          sc_GetISteamStub3 },
            { 15, "GetISteamApps",               sc_GetISteamApps },
            { 16, "GetISteamNetworking",         sc_GetISteamStub3 },
            { 17, "GetISteamRemoteStorage",      sc_GetISteamRemoteStorage },
            { 18, "GetISteamScreenshots",        sc_GetISteamStub3 },
            { 23, "GetISteamHTTP",               sc_GetISteamStub3 },
            { 24, "GetISteamUnifiedMessages",    sc_GetISteamStub3 },
            { 25, "GetISteamController",         sc_GetISteamStub3 },
            { 26, "GetISteamUGC",                sc_GetISteamStub3 },
            { 27, "GetISteamAppList",            sc_GetISteamStub3 },
            { 28, "GetISteamMusic",              sc_GetISteamStub3 },
            { 29, "GetISteamMusicRemote",        sc_GetISteamStub3 },
            { 30, "GetISteamHTMLSurface",        sc_GetISteamStub3 },
            { 34, "GetISteamInventory",          sc_GetISteamStub3 },
            { 35, "GetISteamVideo",              sc_GetISteamStub3 },
        };
        static const steam_vslot_t user_slots[] = {
            {  0, "GetHSteamUser",        su_GetHSteamUser },
            {  1, "BLoggedOn",            su_BLoggedOn },
            {  2, "GetSteamID",           su_GetSteamID },
            { 13, "GetAuthSessionTicket", su_GetAuthSessionTicket },
            { 16, "CancelAuthTicket",     su_CancelAuthTicket },
        };
        static const steam_vslot_t friends_slots[] = {
            {  0, "GetPersonaName",             sf_GetPersonaName },
            {  2, "GetPersonaState",            sf_GetPersonaState },
            {  3, "GetFriendCount",             sf_GetFriendCount },
            {  4, "GetFriendByIndex",           sf_GetFriendByIndex },
            {  6, "GetFriendPersonaState",      sf_GetFriendPersonaState },
            {  7, "GetFriendPersonaName",       sf_GetFriendPersonaName },
            { 28, "ActivateGameOverlay",        st_noop_1 },
            { 29, "ActivateGameOverlayToUser",  st_noop_3 },
            { 30, "ActivateGameOverlayToWeb",   st_noop_1 },
            { 31, "ActivateGameOverlayToStore", st_noop_2 },
            { 43, "SetRichPresence",            st_noop_2 },
            { 45, "GetFriendRichPresence",      sf_GetFriendRichPresence },
        };
        static const steam_vslot_t apps_slots[] = {
            {  0, "BIsSubscribed",             sa_BIsSubscribed },
            {  1, "BIsLowViolence",            st_noop_0 },
            {  2, "BIsCybercafe",              st_noop_0 },
            {  3, "BIsVACBanned",              st_noop_0 },
            {  4, "GetCurrentGameLanguage",    sa_GetCurrentGameLanguage },
            {  5, "GetAvailableGameLanguages", sa_GetAvailableGameLanguages },
            {  6, "BIsSubscribedApp",          sa_BIsSubscribedApp },
            {  7, "BIsDlcInstalled",           sa_BIsDlcInstalled },
            { 14, "InstallDLC",                sa_InstallDLC },
            { 16, "MarkContentCorrupt",        sa_MarkContentCorrupt },
        };
        static const steam_vslot_t rs_slots[] = {
            {  0, "FileWrite",                       st_noop_3 },
            {  1, "FileRead",                        st_noop_3 },
            {  7, "FileShare",                       st_noop64_1 },
            {  9, "FileExists",                      st_noop_1 },
            { 17, "IsCloudEnabledForAccount",        st_noop_0 },
            { 18, "IsCloudEnabledForApp",            st_noop_0 },
            { 24, "UGCDownload",                     st_noop64_3 },
            { 27, "UGCRead",                         st_noop_6 },
            { 29, "PublishWorkshopFile",             st_noop64_8 },
            { 30, "CreatePublishedFileUpdateReq",    st_noop64_2 },
            { 31, "UpdatePublishedFileFile",         st_noop_3 },
            { 32, "UpdatePublishedFilePreviewFile",  st_noop_3 },
            { 33, "UpdatePublishedFileTitle",        st_noop_3 },
            { 34, "UpdatePublishedFileDescription",  st_noop_3 },
            { 37, "UpdatePublishedFileTags",         st_noop_3 },
            { 38, "CommitPublishedFileUpdate",       st_noop64_2 },
            { 39, "GetPublishedFileDetails",         st_noop64_3 },
            { 41, "EnumerateUserPublishedFiles",     st_noop64_1 },
        };

        g_obj_stub           = steam_make_object("Stub",          64, NULL, 0);
        g_obj_user           = steam_make_object("User",          24, user_slots,    (int)(sizeof user_slots / sizeof user_slots[0]));
        g_obj_friends        = steam_make_object("Friends",       52, friends_slots, (int)(sizeof friends_slots / sizeof friends_slots[0]));
        g_obj_apps           = steam_make_object("Apps",          24, apps_slots,    (int)(sizeof apps_slots / sizeof apps_slots[0]));
        g_obj_remote_storage = steam_make_object("RemoteStorage", 48, rs_slots,      (int)(sizeof rs_slots / sizeof rs_slots[0]));
        g_obj_client         = steam_make_object("Client",        40, client_slots,  (int)(sizeof client_slots / sizeof client_slots[0]));
        g_steam_objects_ready = 1;
    }
    pthread_mutex_unlock(&g_steam_mu);
}

/* ---- steam_api.dll C exports (__cdecl) ---------------------------------- */
static void shim_SteamAPI_Init(void) {
    steam_ensure_objects();
    TM_INFO("SteamAPI_Init: offline mode, owned copy");
    RETC(1);
}
static void shim_SteamAPI_IsSteamRunning(void)      { RETC(1); }
static void shim_SteamAPI_Shutdown(void)            { RETC(0); }
static void shim_SteamAPI_RunCallbacks(void)        { RETC(0); }
static void shim_SteamAPI_RegisterCallback(void)    { RETC(0); }
static void shim_SteamAPI_UnregisterCallback(void)  { RETC(0); }
static void shim_SteamAPI_RegisterCallResult(void)  { RETC(0); }
static void shim_SteamAPI_UnregisterCallResult(void){ RETC(0); }
static void shim_SteamAPI_GetHSteamUser(void)       { RETC(1); }
static void shim_SteamAPI_GetHSteamPipe(void)       { RETC(1); }
static void shim_SteamInternal_CreateInterface(void) {
    steam_ensure_objects();
    const char *ver = ARGS(0);
    TM_INFO("SteamInternal_CreateInterface(%s) -> %08X", ver ? ver : "(null)", g_obj_client);
    RETC(g_obj_client);
}

static const tm_shim_def steam_shims[] = {
#define ST(n) TM_SHIM("steam_api.dll", n)
    ST(SteamAPI_Init), ST(SteamAPI_IsSteamRunning), ST(SteamAPI_Shutdown), ST(SteamAPI_RunCallbacks),
    ST(SteamAPI_RegisterCallback), ST(SteamAPI_UnregisterCallback), ST(SteamAPI_RegisterCallResult),
    ST(SteamAPI_UnregisterCallResult), ST(SteamAPI_GetHSteamUser), ST(SteamAPI_GetHSteamPipe),
    ST(SteamInternal_CreateInterface),
#undef ST
};

void tm_steam_register(void) {
    tm_register_shims(steam_shims, sizeof steam_shims / sizeof steam_shims[0]);
}
