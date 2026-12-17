#include "htp.h"
#include "ggml-hexagon.h"
#include "ggml-alloc.h"
#include <jni.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>

enum { Convolution, BinaryOp, ReLU, Interp, Concat };
static const struct layer {
    int op, input[4], channels, kernel, stride;
} layers[] = {
#include "person-layers.h"
};
enum { Count = sizeof(layers)/sizeof(layers[0]), Area = 192*192 };
typedef struct ggml_tensor tensor;
typedef struct {
    ggml_backend_t backend;
    struct ggml_context *ctx, *params;
    ggml_backend_buffer_t weights;
    ggml_gallocr_t memory;
    struct ggml_cgraph *graph;
    tensor *input, *output;
    float logits[2*Area];
} person;

static void person_close(person *p) {
    if (!p) return;
    if (p->memory) ggml_gallocr_free(p->memory);
    if (p->weights) ggml_backend_buffer_free(p->weights);
    if (p->params) ggml_free(p->params);
    if (p->ctx) ggml_free(p->ctx);
    if (p->backend) ggml_backend_free(p->backend);
    free(p);
}

static person *person_open(const char *file) {
    // Let the speech runtime resolve the FastRPC domain and select the DSP
    // architecture before obtaining a handle to the same ggml device.
    qwen_htp *probe=qwen_htp_open();
    if (!probe) return NULL;
    ggml_backend_dev_t dev=ggml_backend_reg_dev_get(ggml_backend_hexagon_reg(),0);
    qwen_htp_close(probe);
    person *p=calloc(1,sizeof(*p));
    if (!p) return NULL;
    FILE *f=fopen(file,"rb");
    if (!f) goto fail;
    p->backend=ggml_backend_dev_init(dev,NULL);
    p->params=ggml_init((struct ggml_init_params){.mem_size=2*Count*ggml_tensor_overhead(),.no_alloc=true});
    struct ggml_context *ctx=p->ctx=ggml_init((struct ggml_init_params){
        .mem_size=1024*ggml_tensor_overhead()+ggml_graph_overhead_custom(1024,false),.no_alloc=true});
    if (!p->backend || !ctx || !p->params) goto fail;
    tensor *v[Count+1], *w[Count]={0}, *b[Count];
    p->input=v[0]=ggml_new_tensor_4d(ctx,GGML_TYPE_F32,192,192,3,1);
    ggml_set_input(p->input);
    for (int i=0;i<Count;i++) {
        const struct layer *l=layers+i;
        tensor *x=v[l->input[0]];
        switch(l->op) {
        case Convolution: {
            int k=l->kernel, s=l->stride, c=l->channels;
            w[i]=ggml_new_tensor_4d(p->params,GGML_TYPE_F32,k,k,x->ne[2],c);
            b[i]=ggml_new_tensor_3d(p->params,GGML_TYPE_F32,1,1,c);
            // SAME_UPPER puts the odd pixel at the right and bottom.
            if (s==2) x=ggml_pad(ctx,x,1,1,0,0);
            int pad=s==1 ? k/2 : 0;
            x=ggml_conv_2d_direct(ctx,w[i],x,s,s,pad,pad,1,1);
            x=ggml_add(ctx,x,b[i]);
            break;
        }
        case ReLU: x=ggml_relu(ctx,x);break;
        case BinaryOp: x=ggml_add(ctx,x,v[l->input[1]]);break;
        case Interp: x=ggml_interpolate(ctx,x,l->stride,l->stride,x->ne[2],1,GGML_SCALE_MODE_BILINEAR);break;
        case Concat:
            for (int j=1;j<4;j++) x=ggml_concat(ctx,x,v[l->input[j]],2);
            break;
        }
        v[i+1]=x;
    }
    p->output=v[Count];
    ggml_set_output(p->output);
    p->weights=ggml_backend_alloc_ctx_tensors(p->params,p->backend);
    if (!p->weights) goto fail;
    ggml_backend_buffer_set_usage(p->weights,GGML_BACKEND_BUFFER_USAGE_WEIGHTS);
    for (int i=0;i<Count;i++) if (w[i]) {
        uint32_t type;
        if (fread(&type,4,1,f)!=1 || type) goto fail;
        tensor *parts[]={w[i],b[i]};
        for (int j=0;j<2;j++) {
            size_t bytes=ggml_nbytes(parts[j]);
            float *data=malloc(bytes);
            if (!data || fread(data,1,bytes,f)!=bytes) { free(data); goto fail; }
            ggml_backend_tensor_set(parts[j],data,0,bytes);
            free(data);
        }
    }
    if (getc(f)!=EOF || ggml_nelements(p->output)!=2*Area) goto fail;
    p->graph=ggml_new_graph_custom(ctx,1024,false);
    ggml_build_forward_expand(p->graph,p->output);
    for (int i=0;i<ggml_graph_n_nodes(p->graph);i++) {
        tensor *t=ggml_graph_node(p->graph,i);
        if (!ggml_backend_supports_op(p->backend,t)) {
            fprintf(stderr,"Unsupported person layer %d %s\n",i,ggml_op_desc(t));
            goto fail;
        }
    }
    p->memory=ggml_gallocr_new(ggml_backend_get_default_buffer_type(p->backend));
    if (!p->memory || !ggml_gallocr_alloc_graph(p->memory,p->graph)) goto fail;
    fclose(f);
    return p;
fail:
    if (f) fclose(f);
    person_close(p);
    return NULL;
}

static float *person_mask(person *p, const float *input) {
    ggml_backend_tensor_set(p->input,input,0,3*Area*sizeof(float));
    if (ggml_backend_graph_compute(p->backend,p->graph)!=GGML_STATUS_SUCCESS) return NULL;
    ggml_backend_tensor_get(p->output,p->logits,0,sizeof(p->logits));
    for (int i=0;i<Area;i++) {
        float diff=p->logits[i]-p->logits[Area+i];
        if (!isfinite(diff)) return NULL;
        p->logits[i]=1.f/(1.f+expf(diff));
    }
    return p->logits;
}

JNIEXPORT jlong JNICALL Java_org_myrec_app_PersonGpuService_openHtp(JNIEnv *env,jobject self,jstring path) {
    (void)self;
    const char *file=(*env)->GetStringUTFChars(env,path,NULL);
    if (!file) return 0;
    person *p=person_open(file);
    (*env)->ReleaseStringUTFChars(env,path,file);
    return (jlong)(intptr_t)p;
}

JNIEXPORT jfloatArray JNICALL Java_org_myrec_app_PersonGpuService_maskHtp(JNIEnv *env,jobject self,jlong h,jfloatArray input) {
    (void)self;
    if (!h || (*env)->GetArrayLength(env,input)!=3*Area) return NULL;
    float *pixels=(*env)->GetFloatArrayElements(env,input,NULL);
    if (!pixels) return NULL;
    float *mask=person_mask((person *)(intptr_t)h,pixels);
    (*env)->ReleaseFloatArrayElements(env,input,pixels,JNI_ABORT);
    if (!mask) return NULL;
    jfloatArray output=(*env)->NewFloatArray(env,Area);
    if (output) (*env)->SetFloatArrayRegion(env,output,0,Area,mask);
    return output;
}

JNIEXPORT void JNICALL Java_org_myrec_app_PersonGpuService_closeHtp(JNIEnv *env,jobject self,jlong h) {
    (void)env;
    (void)self;
    person_close((person *)(intptr_t)h);
}
