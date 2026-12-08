#ifndef POPOPX_PRESETS_H
#define POPOPX_PRESETS_H

#ifdef __cplusplus
extern "C" {
#endif

/* Kinds match the blob header's byte 6 and scripts/presets/gen_preset_blob.py. */
#define POPOPX_PRESET_SMP 0
#define POPOPX_PRESET_XFTP 1

/*
 * Decodes the compiled preset-node blob on demand: unmasks the per-build key, reorders the
 * shuffled segments and returns a malloc'd NUL-terminated UTF-8 string of newline-separated
 * URIs, or NULL when the kind is unknown or the blob fails its shape checks. Release with
 * popopx_preset_nodes_free(), which zeroizes before freeing.
 */
char *popopx_preset_nodes(int kind);
void popopx_preset_nodes_free(char *nodes);

#ifdef __cplusplus
}
#endif

#endif
