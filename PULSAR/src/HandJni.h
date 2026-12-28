#include <dlfcn.h>
#include <stdlib.h>
#include <new>
#include "HandFusion.h"
#include "HandPnp.h"

struct HandSession {
    void *lib;
    hc::Pnp fusion;
};
static void releaseHands(HandSession *s){
    void *lib=s->lib;
    s->fusion.close();
    s->~HandSession();
    dlclose(lib);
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
    if(!s->fusion.open((uintptr_t)info.dli_fbase,cfg,g)){releaseHands(s);return 0;}
    return (jlong)s;
}
extern "C" JNIEXPORT void JNICALL Java_dev_pulsar_vr_HandRun_closeFusion(JNIEnv*,jclass,jlong handle){
    releaseHands((HandSession*)handle);
}
extern "C" JNIEXPORT jboolean JNICALL Java_dev_pulsar_vr_HandRun_receive(
        JNIEnv *env,jclass,jlong handle,jint slot,jlong arrival,jlong us,jfloatArray axis){
    hc::Sample s={us*1e-6,{}};
    env->GetFloatArrayRegion(axis,0,6,s.axis);
    if(env->ExceptionCheck())return false;
    return ((HandSession*)handle)->fusion.push(slot,arrival,s);
}
static_assert(sizeof(hc::Output)==96&&sizeof(hc::Target)==32);
extern "C" JNIEXPORT jint JNICALL Java_dev_pulsar_vr_HandRun_update(
        JNIEnv *env,jobject runner,jlong handle,jlong index,jlong previous,jlong ns,jlong arrival,jlong leadNs,
        jfloatArray head,jdoubleArray acc,jint nl,jfloatArray xy0,jfloatArray q0,
        jint nr,jfloatArray xy1,jfloatArray q1,jobject result,jobject details){
    if(nl<0||nr<0||nl>64||nr>64)return -11;
    hc::Transform pose;
    V g;
    hc::Spots spots[2];
    hc::MatchLog log[2];
    hc::Output out[2];
    hc::Target target[2];
    if(env->GetDirectBufferCapacity(result)!=sizeof out+sizeof target||
       env->GetDirectBufferCapacity(details)!=sizeof log)return -4;
    env->GetFloatArrayRegion(head,0,7,(jfloat*)&pose);
    if(env->ExceptionCheck())return -4;
    env->GetDoubleArrayRegion(acc,0,3,(jdouble*)&g);
    if(env->ExceptionCheck())return -4;
    for(int e=0;e<2;e++){
        auto &s=spots[e];
        s.n=e?nr:nl;
        env->GetFloatArrayRegion(e?xy1:xy0,0,2*s.n,&s.xy[0][0]);
        if(env->ExceptionCheck())return -4;
        env->GetFloatArrayRegion(e?q1:q0,0,4*s.n,&s.quality[0][0]);
        if(env->ExceptionCheck())return -4;
    }
    auto &fusion=((HandSession*)handle)->fusion;
    auto awaitImu=[&](double left,double right){
        jclass cls=env->GetObjectClass(runner);
        if(!cls)return false;
        jmethodID wait=env->GetMethodID(cls,"awaitImu","(DDJ)V");
        if(!wait)return false;
        env->CallVoidMethod(runner,wait,left,right,arrival);
        return !env->ExceptionCheck();
    };
    int rc=fusion.solve(index,previous,ns,arrival,pose,spots,g,leadNs*1e-9,out,target,log,awaitImu);
    if(rc==1){
        auto *dst=(hc::Byte*)env->GetDirectBufferAddress(result);
        memcpy(dst,out,sizeof out);
        memcpy(dst+sizeof out,target,sizeof target);
        memcpy(env->GetDirectBufferAddress(details),log,sizeof log);
    }
    return rc;
}
