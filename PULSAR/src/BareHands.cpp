// Diagnostic first observations. All coordinates in metres or original sensor pixels.
#include "MercuryMath.h"
#include <jni.h>
#include <cstring>
#include <memory>

namespace {
Ray operator+(Ray a, Ray b) { return {a.x+b.x,a.y+b.y,a.z+b.z}; }
Ray operator-(Ray a, Ray b) { return {a.x-b.x,a.y-b.y,a.z-b.z}; }
Ray operator*(Ray a, double s) { return {a.x*s,a.y*s,a.z*s}; }
Ray cross(Ray a, Ray b) { return {a.y*b.z-a.z*b.y,a.z*b.x-a.x*b.z,a.x*b.y-a.y*b.x}; }
Ray rotate(Ray v, Ray q, double w) { return v+cross(q,v*w+cross(q,v))*2; }

struct Tracker {
    Ort::Env env{ORT_LOGGING_LEVEL_WARNING,"PulsarBare"};
    Ort::MemoryInfo cpu = Ort::MemoryInfo::CreateCpu(OrtArenaAllocator,OrtMemTypeDefault);
    Ort::Session detector{nullptr}, keypoint{nullptr};
    Frame frames[2];
    Camera cams[2];
    Ray origin, across, down, normal;
    Pixel grid[2][160*120];
    std::array<float,160*160> pixels{};
    Tile tile;
    static constexpr int shift[2] = {-64,64}; // shift416, undo before stereo geometry
    static constexpr int stride = 1+21*7;
    float result[2*stride];

    explicit Tracker(const double *data) {
        Ray t[2], q[2], axis[2];
        for (int i=0;i<2;i++) {
            const double *p=data+19*i;
            for (int k=0;k<19;k++) if (!std::isfinite(p[k])) throw std::runtime_error("nonfinite calibration");
            q[i]={p[12],p[13],p[14]};
            if (p[0]<=0 || p[1]<=0 || std::abs(dot(q[i],q[i])+p[15]*p[15]-1)>.001)
                throw std::runtime_error("invalid optical intrinsics or rotation");
            axis[i]=rotate({0,0,1},q[i],p[15]);
            t[i]={p[16],p[17],p[18]};
        }
        origin=(t[0]+t[1])*.5;
        across=unit(t[1]-t[0]);
        down=unit(cross(unit(axis[0]+axis[1]),across));
        normal=cross(across,down);
        for (int i=0;i<2;i++) {
            const double *p=data+19*i;
            Camera &c=cams[i];
            std::memcpy(&c,p,12*sizeof(double));
            c.position=dot(t[i],across);
            int k=0;
            for (Ray r : {across,down,normal}) {
                Ray d=rotate(r,q[i],-p[15]);
                c.r[k++]=d.x; c.r[k++]=d.y; c.r[k++]=d.z;
            }
            for (int y=0;y<120;y++) for (int x=0;x<160;x++) {
                Pixel uv=sensor(c,{4.*x-320-shift[i],4.*y-240,416});
                if (uv.u<0 || uv.u>=639 || uv.v<0 || uv.v>=479)
                    throw std::runtime_error("shift416 outside optical frame");
                grid[i][160*y+x]=uv;
            }
        }
    }

    void run() {
        std::fill_n(result,2*stride,0.f);
        const char *inputs[]={"inputImg","lastKeypoints","useLastKeypoints"};
        const char *detNames[]={"hand_exists","cx","cy","size"};
        const char *kpNames[]={"heatmap_xy","scalar_extras"};
        const int64_t ds[]={1,1,160,160}, ks[]={1,1,128,128}, hs[]={1,42}, fs[]={1};
        auto image=Ort::Value::CreateTensor<float>(cpu,pixels.data(),pixels.size(),ds,4);
        float box[2][8];
        bool overlap=false;
        for (int i=0;i<2;i++) {
            pixels.fill(0);
            for (int n=0;n<160*120;n++)
                pixels[3200+n]=interpolate(frames[i],grid[i][n])/255.f;
            normalize(pixels);
            auto out=detector.Run(Ort::RunOptions{nullptr},inputs,&image,1,detNames,4);
            float *b=box[i];
            for (int j=0;j<4;j++) std::copy_n(values(out[j],2),2,b+2*j);
            if (b[0]>.3f && b[1]>.3f) {
                // Square boxes, in units of 320 virtual pixels.
                float a=4*b[6], c=4*b[7];
                if (!(a>0 && c>0)) throw std::runtime_error("invalid detector box");
                auto width=[&](int j) {
                    return std::max(0.f,std::min(b[j]+a/2,b[j+1]+c/2)-std::max(b[j]-a/2,b[j+1]-c/2));
                };
                float intersection=width(2)*width(4);
                if (intersection/(a*a+c*c-intersection)>.4f) overlap=true;
            }
        }
        float history[42]={}, flag=0;
        Ort::Value args[]={Ort::Value::CreateTensor<float>(cpu,tile.data(),tile.size(),ks,4),
                           Ort::Value::CreateTensor<float>(cpu,history,42,hs,2),
                           Ort::Value::CreateTensor<float>(cpu,&flag,1,fs,1)};
        for (int h=0;h<2;h++) {
            float *r=result+h*stride;
            if (box[0][h]<=.3f || box[1][h]<=.3f || (box[0][h]+box[1][h])/2<.92f) continue;
            r[0]=1; // rejected
            if (overlap) continue;
            Ray rays[2][21];
            bool found=true;
            for (int i=0;i<2;i++) {
                Crop crop(box[i],h,shift[i]);
                extract(frames[i],cams[i],crop,tile);
                auto out=keypoint.Run(Ort::RunOptions{nullptr},inputs,args,3,kpNames,2);
                const float *heat=values(out[0],21*484);
                if (1/(1+std::exp(-double(values(out[1],8)[0])))<.97) { found=false; break; }
                for (int j=0;j<21;j++) {
                    Ray a=decode(heat+j*484,crop);
                    rays[i][j]=a;
                    Pixel uv=sensor(cams[i],a);
                    r[1+7*j+2*i]=float(uv.u);
                    r[2+7*j+2*i]=float(uv.v);
                }
            }
            if (!found) continue;
            // Preserve per-eye observations even when stereo intersection is invalid.
            r[0]=2;
            if (320*(box[0][2+h]-box[1][2+h])<=shift[0]-shift[1]) continue;
            double baseline=cams[1].position-cams[0].position;
            int j=0;
            for (;j<21;j++) {
                Ray a=rays[0][j], b=rays[1][j];
                double c=dot(a,b), d=1-c*c;
                if (!(d>0)) break;
                double s=baseline*(a.x-c*b.x)/d, t=baseline*(c*a.x-b.x)/d;
                if (!(s>0 && t>0)) break;
                Ray mid=(a*s+b*t)*.5;
                Ray body=origin+across*mid.x+down*mid.y+normal*mid.z;
                if (!std::isfinite(dot(body,body))) throw std::runtime_error("invalid stereo point");
                r[5+j*7]=float(body.x); r[6+j*7]=float(body.y); r[7+j*7]=float(body.z);
            }
            if (j==21) r[0]=3;
        }
    }
};

void fail(JNIEnv *env,const std::exception &e) {
    if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/io/IOException"),e.what());
}
}

extern "C" JNIEXPORT jlong JNICALL Java_dev_pulsar_vr_BareHands_create(
        JNIEnv *env,jclass,jdoubleArray geometry,jbyteArray det,jbyteArray kp) {
    try {
        double data[38];
        if (env->GetArrayLength(geometry)!=38) throw std::runtime_error("bad calibration size");
        env->GetDoubleArrayRegion(geometry,0,38,data);
        if (env->ExceptionCheck()) return 0;
        auto instance=std::make_unique<Tracker>(data);
        Ort::SessionOptions options;
        options.SetIntraOpNumThreads(1);
        options.SetGraphOptimizationLevel(ORT_ENABLE_ALL);
        for (jbyteArray model : {det,kp}) {
            int n=env->GetArrayLength(model);
            auto bytes=std::make_unique<jbyte[]>(n);
            env->GetByteArrayRegion(model,0,n,bytes.get());
            if (env->ExceptionCheck()) return 0;
            Ort::Session session(instance->env,bytes.get(),n,options);
            (model==det ? instance->detector : instance->keypoint)=std::move(session);
        }
        return reinterpret_cast<jlong>(instance.release());
    } catch (const std::exception &e) { fail(env,e); return 0; }
}

extern "C" JNIEXPORT void JNICALL Java_dev_pulsar_vr_BareHands_detect(
        JNIEnv *env,jclass,jlong handle,jbyteArray pixels,jfloatArray result) {
    try {
        auto *instance=reinterpret_cast<Tracker*>(handle);
        if (!instance || env->GetArrayLength(pixels)!=sizeof instance->frames ||
            env->GetArrayLength(result)!=2*Tracker::stride) throw std::runtime_error("bad stereo input");
        env->GetByteArrayRegion(pixels,0,sizeof instance->frames,reinterpret_cast<jbyte*>(instance->frames));
        if (env->ExceptionCheck()) return;
        instance->run();
        env->SetFloatArrayRegion(result,0,2*Tracker::stride,instance->result);
    } catch (const std::exception &e) { fail(env,e); }
}

extern "C" JNIEXPORT void JNICALL Java_dev_pulsar_vr_BareHands_destroy(JNIEnv*,jclass,jlong handle) {
    delete reinterpret_cast<Tracker*>(handle);
}
