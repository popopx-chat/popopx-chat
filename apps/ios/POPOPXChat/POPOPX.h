//
//  POPOPX.h
//  POPOPX
//
//  Created by Evgeny on 30/05/2022.
//  Copyright © 2022 SimpleX Chat. All rights reserved.
//  Modifications Copyright © 2026 POPOPX Chat.
//

#ifndef POPOPX_h
#define POPOPX_h

#include <POPOPXChat/hs_init.h>
#include <POPOPXChat/objc.h>
#include <stddef.h>

// Decodes a build-time obfuscated preset node list: kind 0 = SMP, kind 1 = XFTP.
// Returns 0 on success with buf NUL-terminated ("\n"-separated hostnames), negative on failure.
extern int popopx_preset_nodes_copy(int kind, char *buf, size_t cap);

// Integration probe from the Haskell core: writes the primary hosts of the
// effective (post-substitution) preset rows, "\n"-joined, same kind codes and
// return contract as popopx_preset_nodes_copy. 0 success, -1 unknown kind,
// -2 null buffer or too small.
extern int popopx_chat_preset_effective_hosts(int kind, char *buf, size_t cap);

extern void hs_init(int argc, char **argv[]);

typedef void* chat_ctrl;

// the last parameter is used to return the pointer to chat controller
extern char *chat_migrate_init_key(char *path, char *key, int keepKey, char *confirm, int backgroundMode, chat_ctrl *ctrl);
extern char *chat_close_store(chat_ctrl ctl);
extern char *chat_reopen_store(chat_ctrl ctl);
extern char *chat_send_cmd_retry(chat_ctrl ctl, char *cmd, int retryNum);
extern char *chat_recv_msg_wait(chat_ctrl ctl, int wait);
extern char *chat_parse_markdown(char *str);
extern char *chat_parse_server(char *str);
extern char *chat_parse_uri(char *str, int safe);
extern char *chat_password_hash(char *pwd, char *salt);
extern char *chat_valid_name(char *name);
// returns the canonical form of a badge code, or an empty string if it does not parse
extern char *chat_parse_badge_code(char *code);
extern int chat_json_length(char *str);
extern char *chat_encrypt_media(chat_ctrl ctl, char *key, char *frame, int len);
extern char *chat_decrypt_media(char *key, char *frame, int len);

// chat_resize_image returns base64 of at most maxSize bytes of PNG (png > 0), JPEG (png == 0), or PNG for an image with transparency, otherwise JPEG (png < 0), or an empty string
extern char *chat_resize_image(char *data, int len, int maxSize, int png);

// chat_resize_image_uri returns a data URI of at most maxSize characters, or an empty string
extern char *chat_resize_image_uri(char *data, int len, int maxSize);

// chat_resize_image_file is chat_resize_image with the image read from the file at path
extern char *chat_resize_image_file(char *path, int maxSize, int png);

// chat_resize_image_file_uri is chat_resize_image_uri with the image read from the file at path
extern char *chat_resize_image_file_uri(char *path, int maxSize);

// chat_write_file returns null-terminated string with JSON of WriteFileResult
extern char *chat_write_file(chat_ctrl ctl, char *path, char *data, int len);

// chat_read_file returns a buffer with:
// result status (1 byte), then if
//   status == 0 (success): buffer length (uint32, 4 bytes), buffer of specified length.
//   status == 1 (error): null-terminated error message string.
extern char *chat_read_file(char *path, char *key, char *nonce);

// chat_encrypt_file returns null-terminated string with JSON of WriteFileResult
extern char *chat_encrypt_file(chat_ctrl ctl, char *fromPath, char *toPath);

// chat_decrypt_file returns null-terminated string with the error message
extern char *chat_decrypt_file(char *fromPath, char *key, char *nonce, char *toPath);

#endif /* POPOPX_h */
