#include "lava.h"
#include "fft.h"
#include <complex.h>
#include "inference.h"
#include <math.h>
#include <onnxruntime_c_api.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define FFT 2048
#define HOP 512
#define BINS 1025
#define MELS 80
static const double pi = 3.14159265358979323846;

struct YrLava {
    YrInference net;
    float window[FFT], filters[MELS][BINS];
};

static float mel(float hz) {
    return hz < 1000 ? hz / (200.0f / 3) : 15 + logf(hz / 1000) / (logf(6.4f) / 27);
}

static float hz(float value) {
    return value < 15 ? value * (200.0f / 3) : 1000 * expf((value - 15) * logf(6.4f) / 27);
}

void yr_lava_close(YrLava *s) {
    if (!s) return;
    yr_inference_close(&s->net);
    free(s);
}

YrLava *yr_lava_open(const char *library, const char *directory, int threads, char *error,
                     size_t size) {
    return yr_lava_open_ex(library, directory, threads, 0, error, size);
}

YrLava *yr_lava_open_ex(const char *library, const char *directory, int threads, int gpu,
                        char *error, size_t size) {
    const char *models[] = {"enhancer_backbone.onnx", "enhancer_spec_head.onnx"};
    YrLava *s = calloc(1, sizeof(*s));
    if (!s) {
        snprintf(error, size, "Out of memory");
        return NULL;
    }
    if (!yr_inference_open(&s->net, library, directory, models, 2, threads, gpu)) {
        snprintf(error, size, "%s", s->net.error);
        yr_lava_close(s);
        return NULL;
    }
    for (int i = 0; i < FFT; i++)
        s->window[i] = .5f - .5f * cosf((float)(2 * pi * i / FFT));
    float edges[MELS + 2];
    for (int i = 0; i < MELS + 2; i++)
        edges[i] = hz(mel(8000) * i / (MELS + 1));
    for (int m = 0; m < MELS; m++)
        for (int f = 0; f < BINS; f++) {
            float frequency = 22050.0f * f / (BINS - 1);
            float left = (frequency - edges[m]) / (edges[m + 1] - edges[m]);
            float right = (edges[m + 2] - frequency) / (edges[m + 2] - edges[m + 1]);
            s->filters[m][f] = fmaxf(0, fminf(left, right)) * 2 / (edges[m + 2] - edges[m]);
        }
    return s;
}

const char *yr_lava_error(const YrLava *s) { return s->net.error; }

static int reflect(int sample, int count) {
    while (sample < 0 || sample >= count)
        sample = sample < 0 ? -sample : count * 2 - 2 - sample;
    return sample;
}

int yr_lava_process(YrLava *s, const float *input, float *output, int samples) {
    if (samples < FFT || samples > 48000 * 30) {
        snprintf(s->net.error, sizeof(s->net.error), "Audio block must contain 2048..1440000 samples");
        return 0;
    }
    const OrtApi *api = s->net.api;
    int frames = (samples - HOP) / HOP + 1, pad = (FFT - HOP) / 2;
    int length = (frames - 1) * HOP + FFT;
    int merge_size = 1;
    while (merge_size < samples) merge_size *= 2;
    float *features = calloc((size_t)frames * MELS, sizeof(float));
    float *wave = calloc((size_t)length * 2, sizeof(float));
    float complex *difference = calloc((size_t)merge_size, sizeof(*difference));
    OrtValue *mel_input = NULL, *hidden = NULL, *head[2] = {NULL, NULL};
    OrtTensorTypeAndShapeInfo *shape = NULL;
    int success = 0;
    if (!features || !wave || !difference) {
        snprintf(s->net.error, sizeof(s->net.error), "Out of memory");
        goto done;
    }
    float complex buffer[FFT];
    float magnitudes[BINS];
    for (int t = 0; t < frames; t++) {
        for (int i = 0; i < FFT; i++)
            buffer[i] = input[reflect(t * HOP + i - pad, samples)] * s->window[i];
        yr_fft2(buffer, FFT, 0);
        for (int f = 0; f < BINS; f++)
            magnitudes[f] = cabsf(buffer[f]);
        for (int m = 0; m < MELS; m++) {
            float value = 0;
            for (int f = 0; f < BINS; f++)
                value += s->filters[m][f] * magnitudes[f];
            features[m * frames + t] = logf(fmaxf(value, 1e-5f));
        }
    }
    int64_t dims[3] = {1, MELS, frames};
    if (!yr_inference_check(&s->net, api->CreateTensorWithDataAsOrtValue(
                        s->net.memory, features, (size_t)frames * MELS * sizeof(float), dims, 3,
                        ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT, &mel_input)))
        goto done;
    const char *in_names[] = {"mel"}, *out_names[] = {"hidden"};
    const OrtValue *inputs[] = {mel_input};
    if (!yr_inference_check(&s->net, api->Run(s->net.sessions[0], NULL, in_names, inputs, 1, out_names, 1, &hidden)))
        goto done;
    const char *head_in[] = {"hidden"}, *head_out[] = {"real", "imag"};
    const OrtValue *hidden_input[] = {hidden};
    if (!yr_inference_check(&s->net, api->Run(s->net.sessions[1], NULL, head_in, hidden_input, 1, head_out, 2, head)))
        goto done;
    if (!yr_inference_check(&s->net, api->GetTensorTypeAndShape(head[0], &shape)))
        goto done;
    size_t elements;
    if (!yr_inference_check(&s->net, api->GetTensorShapeElementCount(shape, &elements)))
        goto done;
    if (elements != (size_t)BINS * frames) {
        snprintf(s->net.error, sizeof(s->net.error), "Unexpected model output");
        goto done;
    }
    float *real, *imag;
    if (!yr_inference_check(&s->net, api->GetTensorMutableData(head[0], (void **)&real)) ||
        !yr_inference_check(&s->net, api->GetTensorMutableData(head[1], (void **)&imag)))
        goto done;
    for (int t = 0; t < frames; t++) {
        for (int f = 0; f < BINS; f++)
            buffer[f] = real[f * frames + t] + I * (f == 0 || f == FFT / 2 ? 0 : imag[f * frames + t]);
        for (int f = BINS; f < FFT; f++)
            buffer[f] = conjf(buffer[FFT - f]);
        yr_fft2(buffer, FFT, 1);
        for (int i = 0; i < FFT; i++) {
            int at = t * HOP + i;
            wave[at] += crealf(buffer[i]) * s->window[i];
            wave[length + at] += s->window[i] * s->window[i];
        }
    }
    int available = length - pad * 2;
    for (int i = 0; i < samples; i++) {
        float restored = i < available ? wave[i + pad] / fmaxf(wave[length + i + pad], 1e-8f) : 0;
        difference[i] = restored - input[i];
    }
    // The complementary crossover keeps the original through 4 kHz and fully blends in restoration at 6 kHz.
    yr_fft2(difference, (size_t)merge_size, 0);
    for (int i = 0; i < merge_size; i++) {
        int frequency = i <= merge_size / 2 ? i : merge_size - i;
        float hz = 48000.0f * frequency / merge_size;
        float t = fmaxf(0, fminf(1, (hz - 4000.0f) / 2000.0f));
        difference[i] *= t * t * (3 - 2 * t);
    }
    yr_fft2(difference, (size_t)merge_size, 1);
    for (int i = 0; i < samples; i++) {
        output[i] = input[i] + crealf(difference[i]);
        if (!isfinite(output[i])) {
            snprintf(s->net.error, sizeof(s->net.error), "Invalid model output");
            goto done;
        }
    }
    success = 1;
done:
    if (shape)
        api->ReleaseTensorTypeAndShapeInfo(shape);
    for (int i = 0; i < 2; i++)
        if (head[i])
            api->ReleaseValue(head[i]);
    if (hidden)
        api->ReleaseValue(hidden);
    if (mel_input)
        api->ReleaseValue(mel_input);
    free(features);
    free(wave);
    free(difference);
    return success;
}
