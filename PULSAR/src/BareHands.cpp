// Stereo observations in metres or original sensor pixels. History is an input only.
#include "MercuryMath.h"
#include <jni.h>
#include <cstring>
#include <memory>
#include <future>
#include <condition_variable>
#include <thread>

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
    Ray origin, across, down, normal, t[2];
    static constexpr double nearScale=0.875;
    Pixel grid[2][160*120],nearGrid[2][160*120];
    std::array<float,160*160> pixels[2]{};
    Tile tiles[2];
    static constexpr int shift[2] = {-64,64}; // shift416, undo before stereo geometry
    static constexpr int stride = 1+21*7;
    float result[2*stride];

    using Preview=std::array<unsigned char,160*120>;
    Preview preview[2];

    // Track a textured patch in the 160x120 rectified images. A match proposes
    // a crop only. Both eyes must independently support the displacement.
    // Use zero-mean normalized correlation so brightness changes cancel out.
    struct Region {
        double x,y,r;
        static Region measure(const Ray *rays,int eye) {
            double xmin=160,ymin=120,xmax=0,ymax=0;
            for(int j=0;j<21;j++){
                Ray v=rays[j];
                if(!(v.z>0))return {};
                double x=80+shift[eye]*.25+104*v.x/v.z,y=60+104*v.y/v.z;
                if(!(x>=0 && x<160 && y>=0 && y<120))return {};
                xmin=std::min(xmin,x);xmax=std::max(xmax,x);
                ymin=std::min(ymin,y);ymax=std::max(ymax,y);
            }
            return {(xmin+xmax)*.5,(ymin+ymax)*.5,std::max(xmax-xmin,ymax-ymin)*.5};
        }
        // Wrist to the mean of the four knuckles, independent of finger curl.
        static double angle(const Ray *rays) {
            double x=0,y=0;
            for(int j:{5,9,13,17}){
                x+=rays[j].x/rays[j].z-rays[0].x/rays[0].z;
                y+=rays[j].y/rays[j].z-rays[0].y/rays[0].z;
            }
            return std::atan2(x,-y);
        }
        bool match(const Preview &old,const Preview &now,int reach,Region &out,const Region &prediction)const {
            double score=0;
            int bx=0,by=0;
            int step=std::max(1,int(std::ceil(r/10)));
            int cx=int(std::round(x)),cy=int(std::round(y));
            int radius=int(r);
            if(radius<4 || cx<radius || cy<radius || cx>=160-radius || cy>=120-radius)return false;
            auto compare=[&](int tx,int ty,double co,double si){
                if(tx<radius || ty<radius || tx>=160-radius || ty>=120-radius)return;
                double a=0,c=0,aa=0,cc=0,ac=0,n=0;
                for(int v=-radius;v<=radius;v+=step)for(int u=-radius;u<=radius;u+=step){
                    int dx=u,dy=v;
                    if(si!=0){
                        dx=int(std::round(co*u+si*v));
                        dy=int(std::round(co*v-si*u));
                        if(std::abs(dx)>radius || std::abs(dy)>radius)continue;
                    }
                    double p=old[(cy+dy)*160+cx+dx], q=now[(ty+v)*160+tx+u];
                    a+=p;c+=q;aa+=p*p;cc+=q*q;ac+=p*q;n++;
                }
                double variance=(aa*n-a*a)*(cc*n-c*c);
                if(variance<=0)return;
                double corr=(ac*n-a*c)/std::sqrt(variance);
                if(corr>score){score=corr;bx=tx;by=ty;}
            };
            if(prediction.r<4)return false;
            int px=int(std::round(prediction.x)),py=int(std::round(prediction.y));
            for(int j=-reach;j<=reach;j++)for(int i=-reach;i<=reach;i++)
                compare(px+i*step,py+j*step,1,0);
            // A coarse stride can miss a rotating edge by one pixel.
            int mx=bx,my=by;
            for(int j=1-step;j<step;j++)for(int i=1-step;i<step;i++)
                compare(mx+i,my+j,1,0);
            // A missed exposure doubles the angular step. Test +/-10 degrees
            // only near the coarse peak, still requiring the same NCC score.
            if(reach==15 && mx>=radius && my>=radius){
                constexpr double turn=10*3.141592653589793/180;
                for(double angle:{-turn,turn})
                    for(int j=-step;j<=step;j++)for(int i=-step;i<=step;i++)
                        compare(mx+i,my+j,std::cos(angle),std::sin(angle));
            }
            if(score<.75)return false;
            out={double(bx),double(by),r};
            return true;
        }
    };
    struct Prior {
        Preview image[2];
        Region region[2]{};
        Ray world[21],cameraPalm{};
        double initialAngle=0, roll=0;
        int64_t ns=0;
    } prior[2]{};
    // Keep only a palm location and size across one rejected observation.
    // Never feed an old landmark to the model after a loss.
    struct Palm {
        Ray center{};
        double span2=0;
        int64_t ns=0;
        static double distance2(Ray a,Ray b) { return dot(a-b,a-b); }
        static Palm measure(const Ray *p,int64_t ns) {
            return {(p[0]+p[5]+p[9]+p[13]+p[17])*.2,
                    std::max(distance2(p[0],p[9]),distance2(p[5],p[17])),ns};
        }
        bool matches(const Palm &own,const Palm &other) const {
            double d=distance2(center,own.center);
            // A valid match stays within one measured palm span and is
            // unambiguously nearer to its own channel. Never swap labels.
            return own.ns && d<std::min(span2,own.span2) &&
                   (!other.ns || d<distance2(center,other.center));
        }
    } palms[2]{};
    enum Counter { Missing, Overlap, Centre, Keypoint, Joint, Disparity, Depth,
                   Complete, Border, BorderPixels, History, Continued, Gap, PriorProjection, WeakContinued, Recovered, Unmatched, Local, Candidate, PeakLeft, PeakRight, PeakStereo, Luma, Contrast, NearComplete,
                   Predicted, Associated, DualLocal, LostDetector, LostIdentity,
                   LostKeypoint, LostGeometry, LostHead, Count };
    jlong stats[2*Count]{};
    unsigned observed=0;

    explicit Tracker(const double *data) {
        Ray q[2], axis[2];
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
                nearGrid[i][160*y+x]=sensor(c,{(4.*x-320-shift[i])/nearScale,(4.*y-240)/nearScale,416});
            }
        }
    }

    // Mercury expects 21 normalized (x,y) pairs in the same tile as inputImg.
    // Use the current detection for the crop, compensating head motion when
    // projecting the last complete world-space skeleton into each camera.
    void projectHistory(const Prior &last, int eye, Ray q, double w, Ray position,
                        const Crop &crop, float *xy) const {
        for (int j=0;j<21;j++) {
            Ray body=rotate(last.world[j]-position,q,-w)-t[eye];
            Ray v={dot(body,across),dot(body,down),dot(body,normal)};
            if (v.z<=0 || sensorDepth(cams[eye],v)<=0) throw BehindCamera();
            auto uv=crop.project(unit(v));
            xy[2*j]=float(uv[0]);
            xy[2*j+1]=float(uv[1]);
        }
    }

    // One outstanding right-eye job. Both eyes finish before any stereo
    // acceptance, history update or reuse of the caller's buffers.
    std::mutex mutex;
    std::condition_variable wake;
    std::packaged_task<void()> job;
    bool stopping=false;
    std::thread right;
    ~Tracker(){
        if(right.joinable()){
            { std::lock_guard<std::mutex> lock(mutex); stopping=true; }
            wake.notify_one();
            right.join();
        }
    }
    template<class F> void eyes(bool parallel,F &work){
        if(!parallel){work(0);work(1);return;}
        if(!right.joinable())right=std::thread([this]{
            for(;;){
                std::unique_lock<std::mutex> lock(mutex);
                wake.wait(lock,[this]{return stopping || job.valid();});
                if(stopping)return;
                auto task=std::move(job);
                lock.unlock();
                task();
            }
        });
        std::packaged_task<void()> task([&work]{work(1);});
        auto done=task.get_future();
        { std::lock_guard<std::mutex> lock(mutex); job=std::move(task); }
        wake.notify_one();
        try{work(0);}
        catch(...){done.wait();throw;}
        done.get();
    }

    void run(bool continuous,int64_t ns,const float *head) {
        Ray q{},position{};
        double w=0;
        if (head) {
            q={head[0],head[1],head[2]};
            w=head[3];
            position={head[4],head[5],head[6]};
        }
        std::fill_n(result,2*stride,0.f);
        const char *inputs[]={"inputImg","lastKeypoints","useLastKeypoints"};
        const char *detNames[]={"hand_exists","cx","cy","size"};
        const char *kpNames[]={"heatmap_xy","scalar_extras"};
        const int64_t ds[]={1,1,160,160}, ks[]={1,1,128,128}, hs[]={1,42}, fs[]={1};
        float box[2][8]{};
        bool overlap=false,nearPair[2]{};
        // AAB: adjacent A frames alternate 1 and 2 UVC ticks (45 Hz).
        // One missed A is 3 ticks. Boundaries are at 2.5 and 3.5 ticks.
        constexpr int64_t adjacent=55555556, afterMiss=77777778;
        bool active[2],canMatch[2],matched[2]{};
        Region candidate[2][2]{},predicted[2][2]{};
        bool associated[2]{};
        double dx[2]{},dy[2]{};
        for(int h=0;h<2;h++){
            const Prior &last=prior[h];
            canMatch[h]=continuous && head && last.ns>0 && ns>last.ns && ns-last.ns<afterMiss;
            active[h]=canMatch[h] && ns-last.ns<adjacent;
        }
        // Predict a search region, never an output joint. Require current
        // image matches in both eyes before omitting the full-frame detector.
        bool evidence[2][2]{};
        auto prepare=[&](int eye){
            for(int n=0;n<160*120;n++)preview[eye][n]=interpolate(frames[eye],grid[eye][n]);
            for(int h=0;h<2;h++)if(canMatch[h]){
                const Prior &last=prior[h];
                Ray rays[21];
                for(int j=0;j<21;j++){
                    Ray v=rotate(last.world[j]-position,q,-w)-t[eye];
                    rays[j]={dot(v,across),dot(v,down),dot(v,normal)};
                }
                predicted[h][eye]=Region::measure(rays,eye);
                evidence[h][eye]=last.region[eye].match(last.image[eye],preview[eye],active[h]?10:15,
                                                        candidate[h][eye],predicted[h][eye]);
            }
        };
        eyes(continuous,prepare);
        for(int h=0;h<2;h++)matched[h]=evidence[h][0] && evidence[h][1];
        const bool search=!matched[0] || !matched[1];
        bool centered=false;
        int focusOffset[2]{};
        constexpr double focus=1.25;
        auto detect=[&](int i,float *b,bool primary){
            auto &pixels=this->pixels[i];
            auto image=Ort::Value::CreateTensor<float>(cpu,pixels.data(),pixels.size(),ds,4);
            pixels.fill(0);
            for (int n=0;n<160*120;n++) {
                int v;
                if(primary)v=preview[i][n];
                else if(centered){
                    Pixel p=sensor(cams[i],{4.*(n%160-80)/focus+focusOffset[i]*4-shift[i],4.*(n/160-60)/focus,416});
                    v=interpolate(frames[i],p);
                }else v=interpolate(frames[i],nearGrid[i][n]);
                pixels[3200+n]=v/255.f;
            }
            normalize(pixels);
            auto out=detector.Run(Ort::RunOptions{nullptr},inputs,&image,1,detNames,4);
            for (int j=0;j<4;j++) std::copy_n(values(out[j],2),2,b+2*j);
        };
        auto detectEye=[&](int i){detect(i,box[i],true);};
        if(search)eyes(continuous,detectEye);
        constexpr float acquisition=.92f;
        auto strong=[](const float b[][8],int h){
            return b[0][h]>.3f && b[1][h]>.3f && (b[0][h]+b[1][h])/2>=acquisition;
        };
        // Use the second detector pass to isolate a separate weak candidate
        // beside a tracked hand, or to search the existing near-field view.
        // Both eyes must qualify. No additional detector pass or model.
        if(continuous && ((!matched[0] && !strong(box,0)) || (!matched[1] && !strong(box,1)))){
            if(matched[0]!=matched[1]){
                int h=matched[0]?1:0;
                centered=box[0][h]>.3f && box[1][h]>.3f;
                for(int i=0;i<2;i++){
                    double x=box[i][2+h]*80;
                    const Region &own=candidate[1-h][i];
                    if(std::abs(x)>80 || std::abs(80+x-own.x)<=own.r)centered=false;
                    // Limit the zoomed view to the calibrated primary field.
                    constexpr int margin=int(80-80/focus);
                    if(centered)focusOffset[i]=std::clamp(int(std::round(x)),-margin,margin);
                }
            }
            float alternate[2][8];
            auto detectAlternate=[&](int i){detect(i,alternate[i],false);};
            eyes(true,detectAlternate);
            for(int h=0;h<2;h++){
                if(matched[h] || strong(box,h) || !strong(alternate,h)) continue;
                if(centered){
                    for(int i=0;i<2;i++){
                        box[i][h]=alternate[i][h];
                        for(int k=2;k<8;k+=2)box[i][k+h]=float(alternate[i][k+h]/focus);
                        box[i][2+h]+=focusOffset[i]/80.f;
                    }
                    continue;
                }
                // Only use the wider view in front of the convergence plane.
                if(alternate[0][2+h]<=alternate[1][2+h]) continue;
                nearPair[h]=true;
                for(int i=0;i<2;i++){
                    box[i][h]=alternate[i][h];
                    // Undo the eye shift before scaling about the optical axis.
                    double offset=shift[i]/320.;
                    box[i][2+h]=float((alternate[i][2+h]-offset)/nearScale+offset);
                    box[i][4+h]=float(alternate[i][4+h]/nearScale);
                    box[i][6+h]=float(alternate[i][6+h]/nearScale);
                }
            }
        }
        // Five-second health counters only, no images or coordinates.
        if(continuous){
            for(int h=0;h<2;h++){
                auto *c=stats+h*Count;
                if(observed%150==0)std::fill(c+PeakLeft,c+NearComplete,0);
                if(box[0][h]>.3f && box[1][h]>.3f)c[Candidate]++;
                c[PeakLeft]=std::max(c[PeakLeft],jlong(box[0][h]*1000));
                c[PeakRight]=std::max(c[PeakRight],jlong(box[1][h]*1000));
                c[PeakStereo]=std::max(c[PeakStereo],jlong((box[0][h]+box[1][h])*500));
                // Channel h reports camera h for these two image statistics.
                double sum=0,squares=0;
                for(int v:preview[h]){sum+=v;squares+=v*v;}
                double avg=sum/preview[h].size();
                c[Luma]+=jlong(avg);
                c[Contrast]+=jlong(std::sqrt(squares/preview[h].size()-avg*avg));
            }
            observed++;
        }
        for(int h=0;h<2;h++){
            const Prior &last=prior[h];
            auto *pair=candidate[h];
            if(strong(box,h))matched[h]=false;
            bool recent=continuous && head && palms[h].ns && ns>palms[h].ns && ns-palms[h].ns<afterMiss;
            if(!last.ns && recent && !strong(box,h)){
                matched[h]=last.region[0].match(last.image[0],preview[0],15,pair[0],last.region[0]) &&
                           last.region[1].match(last.image[1],preview[1],15,pair[1],last.region[1]);
            }
            // Single-hand shape change: the two detectors may disagree on
            // handedness. Each must see a hand overlapping the prediction.
            // Retain the established channel only after 3D palm validation.
            if(active[h] && !matched[h] && !active[1-h] &&
               (box[0][h]<=.3f || box[1][h]<=.3f)){
                associated[h]=true;
                for(int i=0;i<2;i++){
                    const auto &p=predicted[h][i];
                    int label=box[i][h]>.3f?h:1-h;
                    double x=80+80*box[i][2+label], y=60+80*box[i][4+label];
                    double half=box[i][6+label]*160;
                    if(p.r<4 || box[i][label]<=.3f || !(half>0) ||
                       std::max(std::abs(x-p.x),std::abs(y-p.y))>=p.r+half)associated[h]=false;
                    pair[i]=p;
                }
            }
            if(matched[h] || associated[h])for(int i=0;i<2;i++){
                dx[h]+=.5*(pair[i].x-last.region[i].x);
                dy[h]+=.5*(pair[i].y-last.region[i].y);
                box[i][2+h]=float((pair[i].x-80)/80);
                box[i][4+h]=float((pair[i].y-60)/80);
                box[i][6+h]=float(pair[i].r*1.7/160);
            }
        }
        // A rotated hand can fire the opposite detector. Compare both
        // proposed crops before acquiring either channel.
        for(auto &b:box){
            if ((matched[0] || associated[0] || b[0]>.3f) && (matched[1] || associated[1] || b[1]>.3f)) {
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
        // Compare both channels with the same old state, independent of loop order.
        Palm previous[2]={palms[0],palms[1]};
        for (auto &p:previous) {
            if (!continuous || !head || ns<=p.ns || ns-p.ns>=afterMiss) p={};
        }
        for (int h=0;h<2;h++) {
            float *r=result+h*stride;
            auto *counts=stats+h*Count;
            Prior &last=prior[h];
            bool tracked=active[h],local=matched[h];
            if (last.ns && !tracked) counts[Gap]++;
            // Count only transitions from a published skeleton to no skeleton.
            // A prolonged absence must not dominate the loss breakdown.
            const bool wasLive=last.ns!=0;
            auto reject=[&](Counter reason, Counter stage){
                counts[reason]++;
                if(wasLive)counts[head?stage:LostHead]++;
            };
            // A skipped input additionally requires both patch matches.
            bool recent=previous[h].ns && ns-previous[h].ns>=adjacent && (!last.ns || local);
            last.ns=0;
            palms[h]=tracked?previous[h]:Palm{};
            // Acquisition still requires the full detector. For a continuing
            // track, rotation can suppress the detector in either eye.
            bool weak=search && (box[0][h]+box[1][h])/2<acquisition;
            bool recover=recent && weak;
            if (!local && !associated[h] && (box[0][h]<=.3f || box[1][h]<=.3f || (!tracked && weak && !recover))) {
                reject(Missing,LostDetector);
                continue;
            }
            r[0]=1;
            if (overlap && !tracked && !recent) {reject(Overlap,LostIdentity); continue;}
            Ray rays[2][21];
            if (tracked) counts[History]++;
            Counter rejected[2]={Count,Count};
            int clipped[2]={};
            auto inferEye=[&](int i){
                Tile &tile=tiles[i];
                float history[42]={}, flag=0;
                Ort::Value args[]={Ort::Value::CreateTensor<float>(cpu,tile.data(),tile.size(),ks,4),
                                   Ort::Value::CreateTensor<float>(cpu,history,42,hs,2),
                                   Ort::Value::CreateTensor<float>(cpu,&flag,1,fs,1)};
                Counter projection=tracked?PriorProjection:Centre;
                try {
                    Crop crop(box[i],h,shift[i]);
                    if(tracked || local)crop.orient(last.roll);
                    flag=tracked?1.f:0.f;
                    if (tracked) projectHistory(last,i,q,w,position,crop,history);
                    else std::fill_n(history,42,0.f);
                    projection=Centre;
                    extract(frames[i],cams[i],crop,tile,continuous?&clipped[i]:nullptr);
                    projection=Joint;
                    auto out=keypoint.Run(Ort::RunOptions{nullptr},inputs,args,3,kpNames,2);
                    const float *heat=values(out[0],21*484);
                    if (1/(1+std::exp(-double(values(out[1],8)[0])))<.97) { rejected[i]=Keypoint; return; }
                    for (int j=0;j<21;j++) {
                        Ray a=decode(heat+j*484,crop);
                        rays[i][j]=a;
                        Pixel uv=sensor(cams[i],a);
                        r[1+7*j+2*i]=float(uv.u);
                        r[2+7*j+2*i]=float(uv.v);
                    }
                } catch (const BehindCamera&) {
                    if (!continuous) throw;
                    rejected[i]=projection;
                }
            };
            if(continuous)eyes(true,inferEye);
            else{
                inferEye(0);
                if(rejected[0]==Count)inferEye(1);
            }
            for(int n:clipped)if(n){
                counts[Border]++;
                counts[BorderPixels]+=n;
            }
            if(rejected[0]!=Count || rejected[1]!=Count){
                auto reason=rejected[0]!=Count?rejected[0]:rejected[1];
                reject(reason,reason==Keypoint?LostKeypoint:LostGeometry);
                if(reason!=Keypoint){
                    std::fill_n(r,stride,0.f);
                    r[0]=-1;
                }
                continue;
            }
            // Preserve per-eye observations even when stereo intersection is invalid.
            r[0]=2;
            if (320*(box[0][2+h]-box[1][2+h])<=shift[0]-shift[1]) {
                reject(Disparity,LostGeometry);
                continue;
            }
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
            if (j!=21) {reject(Depth,LostGeometry); continue;}
            if (continuous && head) {
                Ray world[21];
                for (int k=0;k<21;k++) {
                    const float *p=r+5+k*7;
                    world[k]=position+rotate({p[0],p[1],p[2]},q,w);
                }
                Palm palm=Palm::measure(world,ns);
                Palm expected=previous[h];
                if(local && !tracked && !overlap && !previous[1-h].ns){
                    // At a 3-tick gap compare with the measured stereo patch
                    // displacement at palm depth. Never move an output point.
                    double depth=dot(last.cameraPalm-origin,normal);
                    // Two nominal frame intervals allow at most two spans.
                    double limit2=4*std::min(palm.span2,expected.span2);
                    if(depth>0 && Palm::distance2(palm.center,expected.center)<limit2){
                        Ray delta=(across*dx[h]+down*dy[h])*(depth/104);
                        expected.center=position+rotate(last.cameraPalm+delta,q,w);
                    }
                }
                // Even a confident detector cannot take over a recent opposite palm.
                bool other=palm.matches(previous[1-h],previous[h]);
                bool verify=local || associated[h] || recover || overlap;
                if(other || (verify && !palm.matches(expected,previous[1-h]))){
                    reject(Unmatched,LostIdentity);
                    continue;
                }
                for(int i=0;i<2;i++)last.region[i]=Region::measure(rays[i],i);
                // Apply the same roll to both eye crops, preserving the
                // acquisition orientation. The inverse is used for history.
                double angle=Region::angle(rays[0]);
                if(!tracked && !local) last.initialAngle=angle;
                last.roll=angle-last.initialAngle;
                last.cameraPalm=rotate(palm.center-position,q,-w);
                std::copy_n(preview,2,last.image);
                if(local)counts[Local]++;
                if(local && tracked)counts[Predicted]++;
                if(associated[h])counts[Associated]++;
                if(!search)counts[DualLocal]++;
                std::copy_n(world,21,last.world);
                last.ns=ns;
                palms[h]=palm;
                if (recover) counts[Recovered]++;
            }
            if(continuous && wasLive && !head)counts[LostHead]++;
            r[0]=3;
            counts[Complete]++;
            if(nearPair[h]) counts[NearComplete]++;
            if (tracked) {
                counts[Continued]++;
                if (weak) counts[WeakContinued]++;
            }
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
        options.SetIntraOpNumThreads(2);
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
        JNIEnv *env,jclass,jlong handle,jbyteArray pixels,jfloatArray result,jboolean continuous,
        jlong ns,jfloatArray head,jlongArray stats) {
    try {
        auto *instance=reinterpret_cast<Tracker*>(handle);
        if (!instance || env->GetArrayLength(pixels)!=sizeof instance->frames ||
            env->GetArrayLength(result)!=2*Tracker::stride || env->GetArrayLength(stats)!=2*Tracker::Count ||
            (head && env->GetArrayLength(head)!=7)) throw std::runtime_error("bad stereo input");
        env->GetByteArrayRegion(pixels,0,sizeof instance->frames,reinterpret_cast<jbyte*>(instance->frames));
        if (env->ExceptionCheck()) return;
        float body[7];
        if (head) {
            env->GetFloatArrayRegion(head,0,7,body);
            if (env->ExceptionCheck()) return;
        }
        instance->run(continuous==JNI_TRUE,ns,head?body:nullptr);
        env->SetLongArrayRegion(stats,0,2*Tracker::Count,instance->stats);
        if (env->ExceptionCheck()) return;
        env->SetFloatArrayRegion(result,0,2*Tracker::stride,instance->result);
    } catch (const std::exception &e) { fail(env,e); }
}

extern "C" JNIEXPORT void JNICALL Java_dev_pulsar_vr_BareHands_destroy(JNIEnv*,jclass,jlong handle) {
    delete reinterpret_cast<Tracker*>(handle);
}
