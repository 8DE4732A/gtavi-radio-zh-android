#ifndef GS_CHIAKI_BRIDGE_H
#define GS_CHIAKI_BRIDGE_H
#ifdef __cplusplus
extern "C" {
#endif
typedef void (*gs_event_cb)(int type, const char *text, void *user);
typedef void (*gs_regist_cb)(int ok, const char *regist_key_hex, const char *morning_hex, const char *nickname, void *user);
int gs_chiaki_linked(void);
int gs_chiaki_connect(const char *host, const char *regist_key_hex, const char *morning_hex, gs_event_cb cb, void *user);
int gs_chiaki_register(const char *host, const char *psn_online_id, const char *pin, gs_regist_cb cb, void *user);
void gs_chiaki_disconnect(void);
void gs_chiaki_set_engine(void *engine_session);
int gs_chiaki_audio_frames(void);
#ifdef __cplusplus
}
#endif
#endif
