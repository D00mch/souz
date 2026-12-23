#pragma once

#include <stddef.h>

#if defined(_WIN32)
#define SOUZ_LLAMA_API __declspec(dllexport)
#else
#define SOUZ_LLAMA_API
#endif

#ifdef __cplusplus
extern "C" {
#endif

typedef void (*souz_llama_stream_callback)(const char * event_json, void * user_data);

SOUZ_LLAMA_API const char * souz_llama_healthcheck(void);
SOUZ_LLAMA_API void * souz_llama_runtime_create(const char * config_json, char * error_buffer, size_t error_buffer_size);
SOUZ_LLAMA_API void souz_llama_runtime_destroy(void * runtime);

SOUZ_LLAMA_API void * souz_llama_model_load(void * runtime, const char * request_json, char * error_buffer, size_t error_buffer_size);
SOUZ_LLAMA_API void souz_llama_model_unload(void * runtime, void * model);

SOUZ_LLAMA_API const char * souz_llama_generate(void * runtime, void * model, const char * request_json, char * error_buffer, size_t error_buffer_size);
SOUZ_LLAMA_API const char * souz_llama_embeddings(void * runtime, void * model, const char * request_json, char * error_buffer, size_t error_buffer_size);
SOUZ_LLAMA_API const char * souz_llama_generate_stream(
    void * runtime,
    void * model,
    const char * request_json,
    souz_llama_stream_callback callback,
    void * user_data,
    char * error_buffer,
    size_t error_buffer_size
);

SOUZ_LLAMA_API void souz_llama_cancel(void * runtime);
SOUZ_LLAMA_API void souz_llama_string_free(const char * ptr);

#ifdef __cplusplus
}
#endif
