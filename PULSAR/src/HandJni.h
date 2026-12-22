#include <dlfcn.h>
#include <stdlib.h>
#include <new>
#include "HandFusion.h"

struct HandSession {
    void *lib;
    hc::Fusion fusion;
};
static void releaseHands(HandSession *s){
    s->fusion.destroy();
    dlclose(s->lib);
    s->~HandSession();
    free(s);
}
extern "C" JNIEXPORT jlong JNICALL Java_dev_pulsar_vr_HandRun_openFusion(
        JNIEnv *env,jclass,jbyteArray config,jbyteArray geometry){
    if(env->GetArrayLength(config)!=0x27e0||env->GetArrayLength(geometry)!=sizeof(Geometry))return 0;
    hc::Byte cfg[0x27e0];
    Geometry g;
    env->GetByteArrayRegion(config,0,sizeof cfg,(jbyte*)cfg);
    if(env->ExceptionCheck())return 0;
    env->GetByteArrayRegion(geometry,0,sizeof g,(jbyte*)&g);
    if(env->ExceptionCheck())return 0;
    void *lib=dlopen("libVR6Dof.so",RTLD_NOW|RTLD_LOCAL);
    if(!lib)return 0;
    void *entry=dlsym(lib,"GetVR6DofInterface");
    Dl_info info;
    if(!entry||!dladdr(entry,&info)||(uintptr_t)entry!=(uintptr_t)info.dli_fbase+0x14ba4c){
        dlclose(lib);return 0;
    }
    void *mem=malloc(sizeof(HandSession));
    if(!mem){dlclose(lib);return 0;}
    HandSession *s=new(mem) HandSession{};
    s->lib=lib;
    if(!s->fusion.init((uintptr_t)info.dli_fbase,cfg,g)){releaseHands(s);return 0;}
    return (jlong)s;
}
extern "C" JNIEXPORT void JNICALL Java_dev_pulsar_vr_HandRun_closeFusion(JNIEnv*,jclass,jlong handle){
    releaseHands((HandSession*)handle);
}
extern "C" JNIEXPORT jboolean JNICALL Java_dev_pulsar_vr_HandRun_receive(
        JNIEnv *env,jclass,jlong handle,jint slot,jlong us,jfloatArray axis){
    hc::Sample s={us*1e-6,{}};
    env->GetFloatArrayRegion(axis,0,6,s.axis);
    if(env->ExceptionCheck())return false;
    return ((HandSession*)handle)->fusion.receive(slot,s);
}
static_assert(sizeof(hc::Observation)==352&&sizeof(hc::Output)==96&&sizeof(hc::Target)==32);
extern "C" JNIEXPORT jint JNICALL Java_dev_pulsar_vr_HandRun_update(
        JNIEnv *env,jclass,jlong handle,jlong ns,jlong leadNs,jfloatArray head,jdoubleArray acc,jbyteArray input,jobject result){
    hc::Transform pose;
    V g;
    hc::Observation obs[2];
    env->GetFloatArrayRegion(head,0,7,(jfloat*)&pose);
    if(env->ExceptionCheck())return -4;
    env->GetDoubleArrayRegion(acc,0,3,(jdouble*)&g);
    if(env->ExceptionCheck())return -4;
    env->GetByteArrayRegion(input,0,sizeof obs,(jbyte*)obs);
    if(env->ExceptionCheck())return -4;
    hc::Output out[2];
    hc::Target target[2];
    if(env->GetDirectBufferCapacity(result)!=sizeof out+sizeof target)return -4;
    auto &fusion=((HandSession*)handle)->fusion;
    int rc=fusion.step(ns*1e-9,pose,g,obs,out,leadNs*1e-9,target);
    if(rc==1)rc=fusion.correct(ns*1e-9,pose,out,target);
    if(rc==1){
        auto *dst=(hc::Byte*)env->GetDirectBufferAddress(result);
        memcpy(dst,out,sizeof out);
        memcpy(dst+sizeof out,target,sizeof target);
    }
    return rc;
}
