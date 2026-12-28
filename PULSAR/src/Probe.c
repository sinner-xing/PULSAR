#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "Pulsar", __VA_ARGS__)
#define FAIL(...) do { snprintf(msg, sizeof msg, __VA_ARGS__); goto done; } while (0)

typedef struct {
    const char *file, *symbol, *name, *input, *output;
    uintptr_t slots[22];
} Module;

// Relative virtual addresses from the 3.5.0.82 runtime, including reserved slots.
#include "tables.h"
#include "Config.h"
#include <stdlib.h>
#include "Stream.h"
#include "Stereo.h"
#include "Optical.h"

typedef int (*Value)(void *, const char *, size_t, void *);
typedef int (*Data)(void *, void *);
typedef struct {
    void *context;
    Value set, get;
    Data retain, release, input, output;
} Callbacks;
_Static_assert(sizeof(Callbacks) == 0x38, "ARM64 callback ABI");

// Unsupported callbacks are visible even when vendor Init ignores their return value.
static int rejectValue(void *context, const char *key, size_t size, void *data) {
    LOG("Unsupported callback %s (%zu bytes)", key ? key : "<null>", size);
    __atomic_store_n(&((Context *)context)->unexpected, 1, __ATOMIC_RELAXED);
    return -1;
}
// .82 S 4ece4c..4ece68 passes {type, payload pointer}. R c18a0..c190c reads event 2.
static int setValue(void *context, const char *key, size_t size, void *data) {
    if (((Context *)context)->index==0 && key && !strcmp(key,"HXR_ALG_EVENT_CALLBACK")
            && data && size==sizeof(uint32_t)) {
        uint32_t event;
        memcpy(&event,data,sizeof event);
        if(event!=4)LOG("SLAM event=%u size=%zu",event,size);
        if (event==2) {
            const void *payload;
            memcpy(&payload,(unsigned char *)data+8,sizeof payload);
            if (payload) {
                int32_t result;
                memcpy(&result,payload,sizeof result);
                LOG("SLAM GetEstimateResult=%d",result);
            } else LOG("SLAM GetEstimateResult null payload");
        }
        if (event!=13) return 0;
    }
    return rejectValue(context,key,size,data);
}
static int getValue(void *context, const char *key, size_t size, void *data) {
    int rc = configValue(context,key,size,data);
    if (rc < 0) return rejectValue(context,key,size,data);
    LOG("GetValue %s -> %d",key,rc);
    return rc;
}
static int rejectData(void *context, void *data) {
    LOG("Unexpected data callback");
    __atomic_store_n(&((Context *)context)->unexpected, 1, __ATOMIC_RELAXED);
    return -1;
}

typedef struct {
    JNIEnv *env;
    jobject live;
    jmethodID await,pose,observe,awaitQuery;
    jbyteArray packets;
    unsigned char *input;
    StereoFrame *frames;
    size_t capacity,end,slots;
    int loaded;
} LiveSource;
static int observeA(void *ptr,int index,uint64_t ns,const float *v){
    LiveSource *src=ptr;
    JNIEnv *env=src->env;
    jfloatArray camera=NULL;
    if(v){
        float xyzw[]={v[4],v[5],v[6],v[3],v[0],v[1],v[2]};
        camera=(*env)->NewFloatArray(env,7);
        if(!camera)return 0;
        (*env)->SetFloatArrayRegion(env,camera,0,7,xyzw);
        if((*env)->ExceptionCheck(env))return 0;
    }
    (*env)->CallVoidMethod(env,src->live,src->observe,(jint)index,(jlong)ns,camera);
    if(camera)(*env)->DeleteLocalRef(env,camera);
    return !(*env)->ExceptionCheck(env);
}
static int publishHead(void *ptr,uint64_t ns,const float *v,uint64_t target,const float *p){
    LiveSource *src=ptr;
    JNIEnv *env=src->env;
    jfloatArray future=NULL;
    if(p){
        float xyzw[]={p[4],p[5],p[6],p[3],p[0],p[1],p[2]};
        future=(*env)->NewFloatArray(env,7);
        if(!future)return 0;
        (*env)->SetFloatArrayRegion(env,future,0,7,xyzw);
        if((*env)->ExceptionCheck(env))return 0;
    }
    (*env)->CallVoidMethod(env,src->live,src->pose,(jlong)ns,v[4],v[5],v[6],v[3],v[0],v[1],v[2],(jlong)target,future);
    if(future)(*env)->DeleteLocalRef(env,future);
    return !(*env)->ExceptionCheck(env);
}
static int awaitQuery(void *ptr,uint64_t ns){
    LiveSource *src=ptr;
    JNIEnv *env=src->env;
    jint ready=(*env)->CallIntMethod(env,src->live,src->awaitQuery,(jlong)ns);
    return (*env)->ExceptionCheck(env)?0:ready;
}
static int awaitLive(void *ptr,int index){
    LiveSource *src=ptr;
    if(index<src->loaded)return 1;
    JNIEnv *env=src->env;
    jint ready=(*env)->CallIntMethod(env,src->live,src->await,index);
    if((*env)->ExceptionCheck(env))return 0;
    if(ready!=1)return ready;
    StereoInput *in=src->frames[index%src->slots].input;
    if(in->end<=src->end||in->end-src->end>src->capacity||in->end%2||!in->ns||
       (index&&in->ns<=src->frames[(index-1)%src->slots].packet.ns))return 0;
    size_t offset=src->end%src->capacity, length=in->end-src->end;
    size_t first=length<src->capacity-offset?length:src->capacity-offset;
    (*env)->GetByteArrayRegion(env,src->packets,offset*40,first*40,(jbyte *)src->input);
    if((*env)->ExceptionCheck(env))return 0;
    if(first<length)
        (*env)->GetByteArrayRegion(env,src->packets,0,(length-first)*40,(jbyte *)(src->input+first*40));
    if((*env)->ExceptionCheck(env))return 0;
    src->end=in->end;
    src->loaded++;
    return 1;
}

// Live owns the pixel slots until Destroy.
JNIEXPORT jobject JNICALL Java_dev_pulsar_vr_Live_allocateFrames(JNIEnv *env,jclass cls,jint count){
    if(count<=0||count>1800)return NULL;
    size_t bytes=(size_t)count*sizeof(StereoInput);
    void *ptr=malloc(bytes);
    if(!ptr)return NULL;
    jobject buffer=(*env)->NewDirectByteBuffer(env,ptr,bytes);
    if(!buffer)free(ptr);
    return buffer;
}
JNIEXPORT void JNICALL Java_dev_pulsar_vr_Live_freeFrames(JNIEnv *env,jclass cls,jobject b){
    free((*env)->GetDirectBufferAddress(env,b));
}

JNIEXPORT jstring JNICALL Java_dev_pulsar_vr_Main_probe(
        JNIEnv *env, jclass cls, jint index, jboolean create, jbyteArray snapshot, jstring model, jbyteArray recording, jobjectArray stereo,jobject trace,jobject live) {
    LiveSource source={0};
    StereoFrame *frames=NULL;
    jsize total=0;
    char msg[1024];
    unsigned char *input=NULL;
    Packet *packets=NULL;
    Session session={0};
    size_t count=0;
    if ((unsigned)index >= sizeof modules / sizeof modules[0]) FAIL("Invalid module");
    if(trace){
        session.trace=(*env)->GetDirectBufferAddress(env,trace);
        if(!session.trace || (*env)->GetDirectBufferCapacity(env,trace)!=8+2048*96) FAIL("Invalid trace buffer");
    }
    if (recording) {
        if (!snapshot || !create) FAIL("Replay requires configuration");
        size_t bytes=(*env)->GetArrayLength(env,recording);
        size_t step=8+bodySize(index);
        if (!bytes || bytes%(2*step)) FAIL("Invalid IMU stream length");
        count=bytes/step;
        packets=calloc(count,sizeof *packets);
        input=malloc(bytes);
        if (!packets || !input) FAIL("IMU allocation failed");
        if(!live)(*env)->GetByteArrayRegion(env,recording,0,(jsize)bytes,(jbyte *)input);
        if ((*env)->ExceptionCheck(env)) goto done;
    }
    if (stereo) {
        total=(*env)->GetArrayLength(env,stereo);
        if (index || !recording || total<2) FAIL("Invalid stereo stream");
        frames=calloc(total,sizeof *frames);
        if (!frames) FAIL("Frame allocation failed");
        size_t end=0;
        for (jsize i=0;i<total;i++) {
            jobject buffer=(*env)->GetObjectArrayElement(env,stereo,i);
            if (!buffer) FAIL("Missing frame %d",i+1);
            StereoInput *in=(*env)->GetDirectBufferAddress(env,buffer);
            jlong bytes=(*env)->GetDirectBufferCapacity(env,buffer);
            (*env)->DeleteLocalRef(env,buffer);
            if(live){
                if(!in||bytes!=sizeof *in)FAIL("Invalid live buffer");
                frames[i].input=in;
                continue;
            }
            if (!in || bytes!=sizeof *in || in->end<=end || in->end>count || in->end%2 ||
                !in->ns || (i && in->ns<=frames[i-1].input->ns)) FAIL("Bad frame %d",i+1);
            end=in->end;
            prepareFrame(&frames[i],in,i+1);
        }
        if(live){
            jclass type=(*env)->GetObjectClass(env,live);
            jmethodID method=(*env)->GetMethodID(env,type,"awaitFrame","(I)I");
            if(!method)goto done;
            jmethodID pose=(*env)->GetMethodID(env,type,"headPose","(JFFFFFFFJ[F)V");
            if(!pose)goto done;
            source=(LiveSource){env,live,method,pose,NULL,NULL,recording,input,frames,count,0,total,0};
            jfieldID continuous=(*env)->GetFieldID(env,type,"continuous","Z");
            if(!continuous)goto done;
            session.continuous=(*env)->GetBooleanField(env,live,continuous);
            jfieldID bridge=(*env)->GetFieldID(env,type,"streamOnly","Z");
            if(!bridge)goto done;
            if((*env)->GetBooleanField(env,live,bridge)){
                source.awaitQuery=(*env)->GetMethodID(env,type,"awaitQuery","(J)I");
                if(!source.awaitQuery)goto done;
                session.awaitQuery=awaitQuery;
            }
            jfieldID bare=(*env)->GetFieldID(env,type,"bare","Ldev/pulsar/vr/BareHands;");
            if(!bare)goto done;
            if(session.continuous || (*env)->GetObjectField(env,live,bare)){
                source.observe=(*env)->GetMethodID(env,type,"observeA","(IJ[F)V");
                if(!source.observe)goto done;
                session.observe=observeA;
            }
            jfieldID hands=(*env)->GetFieldID(env,type,"hands","Ldev/pulsar/vr/HandRun;");
            if(!hands)goto done;
            if((*env)->GetObjectField(env,live,hands)||(*env)->GetBooleanField(env,live,bridge))
                session.pose=publishHead;
            session.source=&source;
            session.await=awaitLive;
        } else if (end!=count) FAIL("Unpaired IMU data");
    }
    const Module *m = &modules[index];
    LOG("%s dlopen", m->file);
    // Probes are serialized by Main. Keep each module loaded for the process.
    static void *handles[3];
    if (!handles[index]) handles[index] = dlopen(m->file, RTLD_NOW | RTLD_LOCAL);
    void *lib = handles[index];
    if (!lib) FAIL("dlopen: %s", dlerror());
    void *entry = dlsym(lib, m->symbol);
    if (!entry) FAIL("dlsym: %s", dlerror());
    Dl_info info;
    if (!dladdr(entry, &info)) FAIL("dladdr: %s", m->symbol);
    uintptr_t base = (uintptr_t)info.dli_fbase;
    const uintptr_t *table = ((const uintptr_t *(*)(void))entry)();
    if ((uintptr_t)table != base + m->slots[0]) FAIL("Unexpected interface address");
    if (table[0] != UINT64_C(0x1abcd2012)) FAIL("Unexpected header: %lx", table[0]);
    for (int i = 1; i < 22; ++i) {
        uintptr_t want = m->slots[i] ? base + m->slots[i] : 0;
        if (table[i] != want) FAIL("Interface mismatch at +0x%x", i * 8);
    }
    if (strcmp((const char *)table[1], m->name)) FAIL("Unexpected module name");
    LOG("%s table verified", m->name);
    if (create) {
        static Context contexts[3];
        Context *ctx=&contexts[index];
        memset(ctx,0,sizeof(*ctx));
        ctx->index=index;
        const char *path=NULL;
        if (snapshot) {
            if ((*env)->GetArrayLength(env,snapshot)!=CONFIG_END) FAIL("Invalid configuration length");
            (*env)->GetByteArrayRegion(env,snapshot,0,CONFIG_END,(jbyte *)ctx->bytes);
            if ((*env)->ExceptionCheck(env)) goto done;
            if (ctx->bytes[0x848]!=1) FAIL("VrConfiguration not valid (+0x848)");
            if (recording && ctx->bytes[0x849]!=1) FAIL("VrConfiguration dispatch incomplete (+0x849)");
            ctx->configured=1;
            if (index==1) {
                if (!model) FAIL("Missing model path");
                path=(*env)->GetStringUTFChars(env,model,NULL);
                if (!path) goto done;
            }
        }
        Callbacks cb = {ctx, setValue, getValue, rejectData, rejectData,
                        rejectData, rejectData};
        LOG("%s register", m->name);
        ((void (*)(const Callbacks *))table[0xa0/8])(&cb);
        LOG("%s create", m->name);
        void *obj = ((void *(*)(const char *, const char *))table[0x20/8])(m->input, m->output);
        int setRc=0, initRc=0, deinitRc=0;
        int ran=0;
        if (obj && snapshot && !__atomic_load_n(&ctx->unexpected,__ATOMIC_RELAXED)) {
            if (path) {
                LOG("%s set model", m->name);
                setRc=((Value)table[0x60/8])(obj,"fmt:ai_path@org:vr6dof",strlen(path),(void *)path);
            }
            if (setRc>=0 && !__atomic_load_n(&ctx->unexpected,__ATOMIC_RELAXED)) {
                LOG("%s init",m->name);
                ran=1;
                initRc=((int (*)(void *))table[0x30/8])(obj);
                LOG("%s init rc=%d",m->name,initRc);
                if (initRc>=0) {
                    if (recording && initRc==0 && __atomic_load_n(&ctx->requested,__ATOMIC_RELAXED)
                            && !__atomic_load_n(&ctx->unexpected,__ATOMIC_RELAXED)) {
                        LOG("%s Start IMU capacity=%zu",m->name,count);
                        if (frames) streamStereo(&session,ctx,table,obj,input,packets,frames,total);
                        else streamImu(&session,ctx,table,obj,input,packets,count);
                        if(live)count=source.end;
                        LOG("%s Start=%d Push=%zu rejected=%zu Stop=%d",m->name,session.start,
                            session.submitted,session.failures,session.stop);
                    }
                    deinitRc=((int (*)(void *))table[0x58/8])(obj);
                    LOG("%s deinit rc=%d",m->name,deinitRc);
                }
            }
        }
        if (obj) {
            LOG("%s destroy", m->name);
            ((void (*)(void *))table[0x28/8])(obj);
        }
        LOG("%s unregister", m->name);
        ((void (*)(void))table[0xa8/8])();
        if (path) (*env)->ReleaseStringUTFChars(env,model,path);
        int rejected=__atomic_load_n(&ctx->unexpected,__ATOMIC_RELAXED);
        int requested=__atomic_load_n(&ctx->requested,__ATOMIC_RELAXED);
        memset(ctx->bytes,0,sizeof ctx->bytes);
        ctx->configured=0;
        if (!obj) FAIL("Create returned null, rejected=%d",rejected);
        if (setRc<0) FAIL("SetValue(ai_path) rc=%d",setRc);
        if (rejected) FAIL("Callback rejected, see logcat");
        if (snapshot) {
            if (!ran) FAIL("Init not called");
            if (initRc<0) FAIL("Init rc=%d, config read=%d",initRc,requested);
            if (deinitRc!=0 || !requested) FAIL("Unverified: init=%d deinit=%d config read=%d",initRc,deinitRc,requested);
            if (recording) {
                Session *s=&session;
                if (!s->started) FAIL("Replay not started: Init=%d Start=%d",initRc,s->start);
                int fail=s->badNumbers || s->waitError || (frames && ((!s->manualEnd && s->images!=(size_t)total) || !s->valid)) || s->failures || s->stop || s->query || s->invalidVector || s->submitted!=count;
                int used=snprintf(msg,sizeof msg,"%s %s  Start=0  Push=%zu/%zu  failed=%zu"
                    "  first failure #%zu rc=%d  last Push=%d  Stop=%d  Deinit=%d",
                    m->name,fail?"FAILED":"OK",s->submitted,count,s->failures,
                    s->firstFailure,s->firstError,s->push,s->stop,deinitRc);
                if (frames) used+=snprintf(msg+used,sizeof msg-used,
                    "\nStereo=%zu/%d  imagePush=%d  wait=%d  Query misses=%zu  valid=%zu  invalid=%zu  nonfinite=%zu",
                    s->images,total,s->imagePush,s->waitError,s->misses,s->valid,s->invalid,s->badNumbers);
                if(s->manualEnd)used+=snprintf(msg+used,sizeof msg-used," end=manual");
                if(live && (trace||s->pose))used+=snprintf(msg+used,sizeof msg-used,
                    "\nPredict@IMU valid=%zu errors=%zu rc=%d invalid=%zu last=%.9f",
                    s->predicted,s->predictErrors,s->predictRc,s->predictInvalid,s->predictSeconds);
                if (s->queried && index==0) {
                    if (s->query) snprintf(msg+used,sizeof msg-used," SLAM Query=%d (no pose)",s->query);
                    else {
                        unsigned state[2];
                        float pose[7];
                        memcpy(state,s->records[0]+8,sizeof state);
                        memcpy(pose,s->records[0]+16,sizeof pose);
                        snprintf(msg+used,sizeof msg-used," SLAM Query=0 raw %.9f s status=%u/%u flag=%u"
                            " p=[%g %g %g] q=[%g %g %g %g]",s->slamSeconds,state[0],state[1],(unsigned)s->records[0][48],
                            pose[0],pose[1],pose[2],pose[3],pose[4],pose[5],pose[6]);
                    }
                } else if (s->queried) {
                    int status[2]; float q[2][4];
                    for (int k=0;k<2;k++) {
                        memcpy(&status[k],s->records[k]+4,4);
                        memcpy(q[k],s->records[k]+20,16);
                    }
                    if (s->query || s->invalidVector)
                        snprintf(msg+used,sizeof msg-used," Query=%d invalidVector=%d",s->query,s->invalidVector);
                    else snprintf(msg+used,sizeof msg-used," Query=0 %llu ns\n0 status=%d q=[%g %g %g %g]"
                        "\n1 status=%d q=[%g %g %g %g]",(unsigned long long)s->ns,
                        status[0],q[0][0],q[0][1],q[0][2],q[0][3],status[1],q[1][0],q[1][1],q[1][2],q[1][3]);
                }
                goto done;
            }
            snprintf(msg,sizeof msg,"%s  Init=%d  Deinit=%d  config read",m->name,initRc,deinitRc);
            goto done;
        }
    }
    snprintf(msg, sizeof msg, "%s  ·  %s", m->name,
             create ? "Create / Destroy returned" : "22/22 ABI");
done:
    free(frames);
    free(input);
    free(packets);
    if ((*env)->ExceptionCheck(env)) return NULL;
    LOG("%s", msg);
    return (*env)->NewStringUTF(env, msg);
}
