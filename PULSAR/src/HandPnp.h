#pragma once
#include <deque>
#include <memory>
#include <cstddef>

// libVR6Dof.so 3.5.0.82, Android arm64 libc++. All borrowed views below
// live until the synchronous PnP solvers, HC trackers and their data are gone.
namespace hc {
struct Spots {
    int n;
    float xy[64][2],quality[64][4]; // area, max depth, mean, peak
};
struct MatchLog {
    int track,p2,status,flags,returned;
    int mask[2];
    Transform optical;
};
static_assert(sizeof(Spots)==1540 && sizeof(MatchLog)==56);
struct Pnp : Fusion {
    using Ref=std::shared_ptr<Byte>;
    struct Eye {
        alignas(16) Byte prefix[0x88];
        std::vector<Ref> blobs;
        Byte tail[0x50];
    } eyes[2];
    struct Module {
        Byte prefix[0x78];
        void *p3,*p2,*track;
        Ref data;
    } module;
    struct Detector {
        Byte prefix[0x108];
        Byte *head;
        Byte pad[0x50];
        std::vector<Byte*> filters;
    } detector;
    static_assert(sizeof(Ref)==16 && sizeof(std::vector<Ref>)==24);
    static_assert(offsetof(Eye,blobs)==0x88 && offsetof(Module,data)==0x90 &&
                  offsetof(Detector,filters)==0x160);
    alignas(16) Byte head[0x160],led[2][16][0x80],filter[2][0x100],imu[2][0xd0];
    std::vector<Ref> controllers;
    struct Report {int64_t arrival;int slot;Sample sample;};
    std::deque<Report> reports;
    bool started;
    int initialized;
    Byte *state(int h)const{
        return get<Byte*>(get<Byte*>(module.data.get(),0x50),h*16);
    }
    bool open(uintptr_t addr,const Byte *cfg,const Geometry &g){
        if(!init(addr,cfg,g))return false;
        for(int h=0;h<2;h++){
            const Byte *model=cfg+0x9f0+h*0xc18;
            if(get<int>(model,0)!=16)return false;
            for(int j=0;j<16;j++){
                const Byte *v=model+4+j*28;
                V pos=g.led[h][j];
                if(get<int>(v,0)!=j||get<float>(v,4)!=(float)pos.x||
                   get<float>(v,8)!=(float)pos.y||get<float>(v,12)!=(float)pos.z)return false;
            }
        }
        put(fn<Byte*(*)()>(0x1df8a8)(),0x24,16);
        fn<Op>(0x1465dc)(head);
        detector.head=head;
        auto &cameraList=*reinterpret_cast<std::vector<Eye*>*>(head+0x80);
        for(int h=0;h<2;h++){
            controllers.push_back(fn<Ref(*)()>(0x13db50)());
            Byte *c=controllers.back().get();
            put(c,0,h);
            struct Rect {int a[4];};
            struct Range {float min,max;};
            reinterpret_cast<std::vector<Rect>*>(c+0x258)->assign(2,get<Rect>((void*)base,0x517970));
            reinterpret_cast<std::vector<Range>*>(c+0x270)->assign(2,Range{-1,-1});
            put(c,0x90,get<Transform>(hands[h].ctrl,0x90));
            fn<void(*)(void*,bool)>(0x143f00)(c,true);
            for(int j=0;j<16;j++){
                Byte *v=led[h][j];
                put(v,0,j);put(v,8,c);
                memcpy(v+16,cfg+0x9f8+h*0xc18+j*28,24);
                Ref ledRef(Ref{},v);
                // 1396c4..d0 inserts the native LedInfo key and shared pointer.
                fn<void(*)(void*,Byte*,Byte*,const Ref&)>(0xfdfd0)(c+8,v,v,ledRef);
            }
            Eye &eye=eyes[h];
            put(eye.prefix,0,cameras[h].info);
            put(eye.prefix,16,head);
            put(eye.prefix,32,480);put(eye.prefix,36,640);
            cameraList.push_back(&eye);
            fn<void(*)(void*,int)>(0x1f1f1c)(filter[h],h);
            detector.filters.push_back(filter[h]);
            fn<void(*)(void*,int)>(0x1ec73c)(imu[h],h);
            put(c,0x1e0,imu[h]);
            initialized++;
        }
        fn<void(*)(void*,const std::vector<Ref>&)>(0x1c8504)(&module,controllers);
        return module.p3&&module.p2&&module.track&&module.data;
    }
    void close(){
        // Only SetController was used. Release its three owning pointers
        // via their deleting destructors, then release the shared PnpData.
        for(void *p:{module.p3,module.p2,module.track})
            if(p)get<Op>(get<void*>(p,0),8)(p);
        module.data.reset();
        if(detector.head){
            reinterpret_cast<std::vector<Eye*>*>(head+0x80)->clear();
            fn<Op>(0x146e9c)(head);
        }
        for(auto &eye:eyes)eye.blobs.clear();
        controllers.clear();
        while(initialized)fn<Op>(0x1ec9f8)(imu[--initialized]);
        destroy();
    }
    bool push(int h,int64_t arrival,const Sample &s){
        if(!receive(h,s))return false;
        // The existing display predictor can use recent reports. The solver
        // receives only the prefix that had arrived at the B frame.
        reports.push_back({arrival,h,s});
        return true;
    }
    template<class AwaitImu>
    int solve(int64_t index,int64_t previous,int64_t ns,int64_t arrival,const Transform &body,
              const Spots *input,V acc,double lead,Output *out,Target *target,MatchLog *log,AwaitImu awaitImu){
        if(previous<=0||previous>=ns||!isfinite(acc.len())||!(acc.len()>0))return -10;
        while(!reports.empty()&&reports.front().arrival<=arrival){
            const Report &r=reports.front();
            alignas(8) Byte event[88]={};
            put(event,8,(int64_t)(r.sample.seconds*1e9));
            memcpy(event+16,r.sample.axis,24);
            put(event,80,r.sample.seconds);
            fn<void(*)(void*,void*)>(0x1ed768)(imu[r.slot],event);
            reports.pop_front();
        }
        for(auto &buffer:imu)if(!(fn<double(*)(void*)>(0x1ed354)(buffer)>0))return 2;
        double t=ns*1e-9+shift;
        put(head,0,index);
        fn<void(*)(void*,double,const void*,const void*)>(0x146cb4)(head,t,&body,&body.px);
        for(int e=0;e<2;e++){
            Eye &eye=eyes[e];
            eye.blobs.clear();
            const Spots &s=input[e];
            if(s.n<0||s.n>64)return -11;
            for(int j=s.n-1;j>=0;j--){
                const float *q=s.quality[j];
                if(!(q[0]>0&&q[1]>0&&isfinite(q[0])&&isfinite(q[1])&&q[2]>=0&&q[2]<=q[3]&&
                     q[3]<=255&&q[3]==floorf(q[3])))return -12;
                alignas(16) Byte px[0x98]={};
                memcpy(px,s.xy[j],8);memcpy(px+0x14,q,8);
                put(px,0x3c,q[2]);px[0x40]=(Byte)q[3];
                fn<Ref(*)(Eye*,const Byte*)>(0x14278c)(&eye,px);
            }
            Byte *c=controllers[e].get();
            fn<void(*)(void*,bool)>(0x1f1fac)(filter[e],!(get<int>(c,0x1c0)&6));
            if(!started)put(c,0x1f8,previous*1e-9+shift);
            fn<void(*)(void*,double,double,const Ref&,const void*)>(0x13ae54)(
                &detector,get<double>(c,0x1f8),t+get<double>(c,0x208),controllers[e],c+0x1e0);
        }
        started=true;
        Ref hr(Ref{},head);
        Byte *pd=module.data.get();
        fn<void(*)(void*,const Ref&)>(0x1c080c)(pd,hr);
        fn<Op>(0x1cdce8)(module.track);
        for(int h=0;h<2;h++)log[h].track=get<int>(state(h),0x20c);
        alignas(16) Transform ext;
        fn<void(*)(void*,int,int,void*,void*)>(0x1c07ec)(pd,1,0,&ext,&ext.px);
        fn<void(*)(void*,void*,void*)>(0x1c32c4)(pd,&ext,&ext.px);
        fn<Op>(0x19ded8)(module.p2);
        for(int h=0;h<2;h++)log[h].p2=get<int>(state(h),0x20c);
        fn<void(*)(void*,const Ref&)>(0x1add38)(module.p3,module.data);
        // CheckNeedP3P returns a bit per hand (2 for right only).
        if(fn<unsigned(*)(void*)>(0x1bec28)(pd))fn<Op>(0x1ad1ec)(module.p3);
        fn<Op>(0x1c0c00)(pd);
        double ends[2],required[2]={};
        Q r={{body.x,body.y,body.z},body.w};
        V p={body.px,body.py,body.pz},gravity=r.turn(acc)*(9.8/acc.len());
        for(int h=0;h<2;h++){
            Byte *c=controllers[h].get();
            Tracker &a=hands[h];
            MatchLog &m=log[h];
            ends[h]=t+get<double>(a.state(),256);
            m.returned=fn<bool(*)(void*,const Ref&,Ref&)>(0x17915c)(a.tracker,hr,controllers[h]);
            m.flags=get<int>(c,0x1c0);
            m.status=get<int>(state(h),0x20c);
            m.optical=get<Transform>(c,0x120);
            m.mask[0]=m.mask[1]=0;
            for(int e=0;e<2;e++)for(const auto &b:eyes[e].blobs){
                Byte *l=get<Byte*>(b.get(),0x28);
                if(!l||get<Byte*>(l,8)!=c)continue;
                unsigned k=get<unsigned>(l,0)-16*h;
                if(k>=16||(m.mask[e]&(1<<k)))return -13;
                m.mask[e]|=1<<k;
            }
            Byte *match=get<Byte*>(state(h),0x1d0);
            if((m.status>>16==1)!=(match!=nullptr)||
               __builtin_popcount(m.mask[0])+__builtin_popcount(m.mask[1])!=(match?get<int>(match,0x250):0))return -14;
            if(m.returned){
                Transform w=get<Transform>(c,0x40);
                V up=Q{{w.x,w.y,w.z},w.w}.inv().turn({0,0,1});
                float v[]={(float)up.x,(float)up.y,(float)up.z};
                fn<void(*)(void*,const float*)>(0x1f33b0)(filter[h],v);
            }
            if(a.tracker[0]&&(m.flags&8))required[h]=get<double>(c,0x1f8)+lead;
        }
        // New reports extend prediction only. The optical prefix was frozen at arrival.
        if(lead>0&&!awaitImu(required[0],required[1]))return -15;
        for(int h=0;h<2;h++){
            int rc=publish(hands[h],controllers[h].get(),r,p,gravity,ends[h],log[h].optical,out[h],lead,target[h]);
            if(rc!=1)return rc;
        }
        return 1;
    }
};
}
