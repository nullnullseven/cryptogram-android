#ifndef SQLCIPHER_BORINGSSL_H
#define SQLCIPHER_BORINGSSL_H

#include <string.h>
#include <openssl/evp.h>
#include <openssl/hmac.h>

#define OSSL_PARAM_UTF8_STRING 4
#define OSSL_PARAM_END { NULL, 0, NULL, 0, 0 }

struct ossl_param_st {
    const char *key;
    unsigned int type;
    const char *data;
    size_t size, filled;
};

typedef struct {
    int unused;
} EVP_MAC;

typedef HMAC_CTX EVP_MAC_CTX;

static EVP_MAC *EVP_MAC_fetch(void *library, const char *name, const char *properties) {
    static EVP_MAC hmac;
    return strcmp(name, "HMAC") == 0 ? &hmac : NULL;
}

static void EVP_MAC_free(EVP_MAC *mac) {
}

static EVP_MAC_CTX *EVP_MAC_CTX_new(EVP_MAC *mac) {
    return HMAC_CTX_new();
}

static void EVP_MAC_CTX_free(EVP_MAC_CTX *ctx) {
    HMAC_CTX_free(ctx);
}

static int EVP_MAC_init(EVP_MAC_CTX *ctx, const unsigned char *key, size_t length, const OSSL_PARAM *params) {
    const EVP_MD *digest = EVP_get_digestbyname(params[0].data);
    return digest != NULL && HMAC_Init_ex(ctx, key, length, digest, NULL);
}

static int EVP_MAC_update(EVP_MAC_CTX *ctx, const unsigned char *data, size_t length) {
    return HMAC_Update(ctx, data, length);
}

static int EVP_MAC_final(EVP_MAC_CTX *ctx, unsigned char *out, size_t *written, size_t size) {
    unsigned int length = (unsigned int) HMAC_size(ctx);
    if (out != NULL && (size < length || !HMAC_Final(ctx, out, &length))) {
        return 0;
    }
    *written = length;
    return 1;
}

#endif
