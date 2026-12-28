#include "HandRef.h"
#include <stdlib.h>
// .82 arm64 only. The native tracker owns its HcState, covariance and update.
// All camera, observation and controller views are borrowed for ProcessData.
namespace hc {
using Byte=unsigned char;
template<class T> static T get(const void *p,int offset){
    T v;
    memcpy(&v,(const Byte*)p+offset,sizeof v);
    return v;
}
template<class T> static void put(void *p,int offset,T v){
    memcpy((Byte*)p+offset,&v,sizeof v);
}
struct Q {
    V a;double w;
    Q inv()const{return {a*(-1),w};}
    Q operator*(Q b)const{return {b.a*w+a*b.w+a.cross(b.a),w*b.w-a.dot(b.a)};}
    V turn(V v)const{return v+a.cross(v*w+a.cross(v))*2;}
    Q unit()const{
        double d=sqrt(w*w+a.dot(a));
        return {a*(1/d),w/d};
    }
};
static Q rotation(Basis b){
    double x=b.x.x,y=b.y.y,z=b.z.z;
    Q q;
    if(x+y+z>0)q={{b.y.z-b.z.y,b.z.x-b.x.z,b.x.y-b.y.x},1+x+y+z};
    else if(x>=y&&x>=z)q={{1+x-y-z,b.x.y+b.y.x,b.x.z+b.z.x},b.y.z-b.z.y};
    else if(y>=z)q={{b.x.y+b.y.x,1+y-x-z,b.y.z+b.z.y},b.z.x-b.x.z};
    else q={{b.x.z+b.z.x,b.y.z+b.z.y,1+z-x-y},b.x.y-b.y.x};
    return q.unit();
}
struct Transform {float x,y,z,w,px,py,pz;};
static Transform pose(Q q,V p){
    return {(float)q.a.x,(float)q.a.y,(float)q.a.z,(float)q.w,(float)p.x,(float)p.y,(float)p.z};
}
struct Point {int id;float uv[2][2];};
struct Observation {Transform model;int n;Point hits[16];};
inline void pack(Observation &o,Pose p,const Result &result,const float *left,const float *right){
    o.model=hc::pose(hc::rotation(p.r),p.t);
    o.n=result.n;
    for(int k=0;k<o.n;k++){
        Match m=result.hits[k];
        o.hits[k].id=m.id;
        for(int e=0;e<2;e++)memcpy(o.hits[k].uv[e],(e?right:left)+2*m.idx[e],2*sizeof(float));
    }
}
struct Sample {double seconds;float axis[6];};
struct Output {
    int active,valid,loss;
    Transform relative;
    double dt;
    double start,end;
    Transform predictedWorld;
    int predicted;
    void tracking(int initialized,int flags){
        active=initialized;
        // Controller bit 3 describes the match. Only an active tracker supplies a pose.
        valid=active && (flags&8);
    }
};
struct Target {Transform world;int predicted;};
struct Camera {
    alignas(16) Byte data[160],info[144],blob[16][96];
    void *refs[16][2];
    void init(const Cam &c,int e){
        put(data,0,info);
        put(info,0,e);
        memcpy(info+8,&c.fx,4*8);
        put(info,48,c.a);put(info,56,c.b);
        put(info,72,c.p);put(info,80,c.q);
        put(info,96,c.c);put(info,104,c.d);
        Q q=Q{c.axis,c.w}.inv();
        put(info,112,pose(q,q.turn(c.t)*(-1)));
    }
    void observe(const Geometry &g,int h,int e,const Observation &o,Byte *ctrl){
        for(int i=0;i<o.n;i++){
            Byte *b=blob[i];
            refs[i][0]=b;
            memcpy(b+4,o.hits[i].uv[e],8);
            put(b,40,b+64);
            put(b,72,ctrl);
            V v=g.led[h][o.hits[i].id];
            put(b,80,(float)v.x);put(b,84,(float)v.y);put(b,88,(float)v.z);
        }
        put(data,136,refs);put(data,144,refs+o.n);put(data,152,refs+16);
    }
};
// Compare completed forecasts only with uninterrupted, visible B samples.
// Keep the estimate outside HcState so recovery uses the native EKF unchanged.
struct Velocity {
    struct Forecast {double issued,span;V pos;Forecast *next;};
    Forecast *pending;
    bool visible,estimated;
    double last,source,horizon;
    V previous,residual,opticalError;
    void clear(){
        while(pending){
            Forecast *f=pending;
            pending=f->next;
            free(f);
        }
    }
    static void shift(Transform &p,V d){
        p.px+=d.x;p.py+=d.y;p.pz+=d.z;
    }
    bool apply(double stamp,Q r,V p,Output &v,Target &target){
        if(!v.active||!v.valid){
            clear();
            if(!v.active)estimated=false;
            if(visible&&estimated){
                // Only include the component confirmed by the last optical error.
                // Bound it by both the projection and the observed position gap.
                double along=residual.dot(opticalError);
                double gap2=opticalError.dot(opticalError);
                if(along>0&&gap2>0)
                    residual=residual+opticalError*(along<gap2?along/gap2:1);
            }
            visible=false;
            if(estimated){
                double dt=stamp-last;
                // Initial slope is residual/horizon. Bound the displacement by the
                // measured residual and preserve relative motion from B to display.
                V d=residual*(dt/(horizon+dt));
                shift(v.relative,r.inv().turn(d));
                if(v.predicted)shift(v.predictedWorld,d);
                if(target.predicted)shift(target.world,d);
            }
            return true;
        }
        if(!visible)estimated=false;
        V now=p+r.turn({v.relative.px,v.relative.py,v.relative.pz});
        for(Forecast **link=&pending;*link;){
            Forecast *f=*link;
            double t=f->issued+f->span;
            if(t>stamp){link=&f->next;continue;}
            if(t>last&&(!estimated||f->issued>source)){
                V observed=previous+(now-previous)*((t-last)/(stamp-last));
                residual=observed-f->pos;
                if(!isfinite(residual.len()))return false;
                source=f->issued;
                horizon=f->span;
                estimated=true;
            }
            *link=f->next;
            free(f);
        }
        if(v.predicted){
            Forecast *f=(Forecast*)malloc(sizeof(Forecast));
            if(!f)return false;
            Transform &w=v.predictedWorld;
            *f={stamp,v.end-v.start,{w.px,w.py,w.pz},pending};
            pending=f;
        }
        visible=true;
        previous=now;
        last=stamp;
        return true;
    }
};
struct Tracker {
    Velocity velocity;
    alignas(16) Byte tracker[0xb0],imu[0xd0],ctrl[0x210];
    double latest,first;
    Byte *state()const{return get<Byte*>(tracker,16);}
};
struct Fusion {
    uintptr_t base;
    double shift;
    Geometry geometry;
    Tracker hands[2];
    Camera cameras[2];
    int created;
    template<class F> F fn(int off)const{return (F)(base+off);}
    using Op=void(*)(void*);
    bool init(uintptr_t addr,const Byte *config,const Geometry &g){
        base=addr;
        geometry=g;
        shift=-get<double>(config,0x8d8)-.006;
        if(!isfinite(shift))return false;
        for(int h=0;h<2;h++){
            cameras[h].init(g.cam[h],h);
            Tracker &a=hands[h];
            fn<Op>(0x17852c)(a.tracker);
            if(!fn<bool(*)(void*)>(0x1785f8)(a.tracker))return false;
            fn<void(*)(void*,int)>(0x1ec73c)(a.imu,h);
            created++;
            put(a.ctrl,0,h+1);
            put(a.ctrl,0x1c0,1);
            put(a.ctrl,0x1e0,a.imu);
            int off=0x1060+h*0xc18;
            Q q=get<Q>(config,off);
            V p=get<V>(config,off+32);
            if(!(fabs(q.w*q.w+q.a.dot(q.a)-1)<.001&&isfinite(p.len())))return false;
            put(a.ctrl,0x90,pose(q,p));
        }
        return true;
    }
    void destroy(){
        while(created){
            Tracker &a=hands[--created];
            a.velocity.clear();
            fn<Op>(0x178578)(a.tracker);
            fn<Op>(0x1ec9f8)(a.imu);
        }
    }
    bool receive(int h,const Sample &s){
        Tracker &a=hands[h];
        if(!(s.seconds>a.latest)||!(s.axis[0]||s.axis[1]||s.axis[2]))return false;
        alignas(8) Byte event[88]={};
        put(event,8,(int64_t)(s.seconds*1e9));
        memcpy(event+16,s.axis,24);
        put(event,80,s.seconds);
        fn<void(*)(void*,void*)>(0x1ed768)(a.imu,event);
        // ReceiveImu seeds its clock on the first report, without inserting it.
        if(a.latest&&!a.first)a.first=s.seconds;
        a.latest=s.seconds;
        return true;
    }
    // H 1556b0..155710 gates the output pass on the buffer's actual end.
    // PredictImu uses fixed +Z gravity. Rotate only the temporary world frame.
    bool predict(Tracker &a,const Byte *ctrl,V gravity,Transform m,Output &v,double end){
        v.end=end;
        v.start=get<double>(ctrl,0x1f8);
        if(!(v.end>v.start&&v.end-v.start<=.5)||get<int>(ctrl,0x1f4)==4)return true;
        V up=gravity.unit();
        V axis=fabs(up.x)<fabs(up.y)?V{1,0,0}:V{0,1,0};
        V x=axis.cross(up).unit();
        Q level=rotation({x,up.cross(x),up}).inv();
        Transform i=get<Transform>(ctrl,0x40);
        Q wi=level*Q{{i.x,i.y,i.z},i.w};
        alignas(16) Byte state[0x100]={},output[0xb0]={};
        put(output,0xa8,get<int>(ctrl,0));
        put(state,0,v.start);
        memcpy(state+0x10,ctrl+0x68,12);  // local velocity
        put(state,0x60,pose(wi,{0,0,0}));  // displacement from current IMU origin
        memcpy(state+0x7c,ctrl+0x74,24);  // gyro and accelerometer biases
        memcpy(state+0x94,ctrl+0xf0,36);
        memcpy(state+0xb8,ctrl+0xcc,36);
        void *imuRef[]={a.imu,nullptr};
        fn<void(*)(void*,double,double,void*,void*)>(0x15580c)(output,v.start,v.end,state,imuRef);
        Transform delta=get<Transform>(state,0x60);
        Q world=level.inv()*Q{{delta.x,delta.y,delta.z},delta.w};
        Q model=world*Q{{m.x,m.y,m.z},m.w};
        V origin=V{i.px,i.py,i.pz}+level.inv().turn({delta.px,delta.py,delta.pz});
        V pos=origin+world.turn({m.px,m.py,m.pz});
        if(!(isfinite(pos.len())&&fabs(model.a.dot(model.a)+model.w*model.w-1)<.001))return false;
        v.predictedWorld=pose(model,pos);
        v.predicted=1;
        return true;
    }
    int correct(double stamp,const Transform &head,Output *out,Target *target){
        Q r={{head.x,head.y,head.z},head.w};
        V p={head.px,head.py,head.pz};
        for(int h=0;h<2;h++)
            if(!hands[h].velocity.apply(stamp,r,p,out[h],target[h]))return -7;
        return 1;
    }
    int publish(Tracker &a,const Byte *ctrl,Q r,V p,V gravity,double imuTime,const Transform &opticalPose,
                Output &v,double lead,Target &target){
        v={};
        target={};
        v.tracking(a.tracker[0],get<int>(ctrl,0x1c0));
        v.loss=get<int>(a.tracker,64);
        // The SDK invalidates the EKF clock offset on loss (it can be NaN).
        // An inactive output carries status only, never EKF data or predictions.
        if(!v.active)return 1;
        Byte *s=a.state();
        v.dt=get<double>(s,256);
        if(!v.valid&&a.velocity.estimated){
            // Query the same interpolated endpoint as 17967c. The newest
            // report can be later than this B frame. Discard the pre-stop
            // velocity estimate for the rest of this loss interval.
            struct Range {double start,end;bool interpolate;} range{imuTime,imuTime,true};
            struct Events {Byte *begin,*end,*capacity;} events{};
            int rc=fn<int(*)(void*,const Range*,Events*)>(0x1eccac)(a.imu,&range,&events);
            bool one=events.begin&&events.end==events.begin+88;
            bool stationary=one&&events.begin[72];
            if(events.begin)fn<Op>(0xfc490)(events.begin);
            if(rc||!one)return -8;
            if(stationary)a.velocity.estimated=false;
        }
        Transform i=get<Transform>(s,0),m=get<Transform>(s,224);
        Q world=Q{{i.x,i.y,i.z},i.w}.inv();
        Q model=r.inv()*world*Q{{m.x,m.y,m.z},m.w};
        V pos=r.inv().turn(V{i.px,i.py,i.pz}+world.turn({m.px,m.py,m.pz})-p);
        if(!(isfinite(pos.len())&&fabs(model.a.dot(model.a)+model.w*model.w-1)<.001))return -3;
        v.relative=pose(model,pos);
        if(v.valid){
            V optical={opticalPose.px,opticalPose.py,opticalPose.pz};
            a.velocity.opticalError=r.turn(optical-pos);
        }
        double latest=fn<double(*)(void*)>(0x1ed354)(a.imu);
        if(!predict(a,ctrl,gravity,m,v,latest))return -5;
        // The common device-time interval starts at B, after each hand's own clock correction.
        double end=v.start+lead;
        if(lead>0&&lead<=.5&&end<=latest&&v.start>=fn<double(*)(void*)>(0x1ed294)(a.imu)){
            Output common={};
            if(!predict(a,ctrl,gravity,m,common,end))return -6;
            target={common.predictedWorld,common.predicted};
        }
        return 1;
    }
    int step(double stamp,const Transform &head,V acc,const Observation *obs,Output *out,double lead,Target *target){
        double t=stamp+shift;
        for(auto &a:hands){
            double end=t+get<double>(a.state(),256);
            if(!isfinite(end))return -1;
            if(end>a.latest||!a.first)return 0;
            if(end<=a.first)return 2;
        }
        Q r={{head.x,head.y,head.z},head.w};
        V p={head.px,head.py,head.pz};
        if(!(acc.len()>0&&isfinite(acc.len())))return -2;
        V gravity=r.turn(acc)*(9.8/acc.len());
        alignas(16) Byte info[0x160]={};
        void *eyes[]={cameras[0].data,cameras[1].data};
        put(info,8,t);put(info,32,head);
        put(info,128,eyes);put(info,136,eyes+2);put(info,144,eyes+2);
        for(int h=0;h<2;h++){
            Tracker &a=hands[h];
            Byte *s=a.state();
            put(s,64,(float)gravity.x);put(s,68,(float)gravity.y);put(s,72,(float)gravity.z);
            const Observation &o=obs[h];
            if(o.n){
                Transform m=o.model;
                put(a.ctrl,0x120,m);
                put(a.ctrl,0x140,pose(r*Q{{m.x,m.y,m.z},m.w},p+r.turn({m.px,m.py,m.pz})));
            }
            for(int e=0;e<2;e++)cameras[e].observe(geometry,h,e,o,a.ctrl);
            HeadRef headRef{info,nullptr,false};
            void *ctrlRef[]={a.ctrl,nullptr};
            // 1792d8 uses the clock correction before the visual update.
            double imuTime=t+get<double>(s,256);
            fn<bool(*)(void*,void*,void*)>(0x17915c)(a.tracker,&headRef,ctrlRef);
            if(headRef.failed)return -9;
            int rc=publish(a,a.ctrl,r,p,gravity,imuTime,o.model,out[h],lead,target[h]);
            if(rc!=1)return rc;
        }
        return 1;
    }
};
}
