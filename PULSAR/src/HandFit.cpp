// Stereo controller fitting. Column rotations.
#include <math.h>
#include <stdio.h>
#include <stdint.h>
#include <string.h>
#include <time.h>
#include <vector>
struct V {
    double x,y,z;
    V operator+(V b)const{return {x+b.x,y+b.y,z+b.z};}
    V operator-(V b)const{return {x-b.x,y-b.y,z-b.z};}
    V operator*(double s)const{return {x*s,y*s,z*s};}
    double dot(V b)const{return x*b.x+y*b.y+z*b.z;}
    V cross(V b)const{return {y*b.z-z*b.y,z*b.x-x*b.z,x*b.y-y*b.x};}
    double len()const{return sqrt(dot(*this));}
    V unit()const{return *this*(1/len());}
};
struct Basis {
    V x,y,z;
    V apply(V v)const{return x*v.x+y*v.y+z*v.z;}
    V inv(V v)const{return {x.dot(v),y.dot(v),z.dot(v)};}
};
struct Pose {Basis r;V t;};
struct Cam {
    double fx,fy,cx,cy,a,b,unused,c,d,p,q,pad;
    V axis;
    double w;
    V t;
    V ray(double u,double v)const{
        double X=(u-cx)/fx,Y=(v-cy)/fy,x=X,y=Y;
        for(int j=0;j<40;j++){
            double r=sqrt(x*x+y*y);
            if(r==0)break;
            double h=atan(r),s=h*h,f=h*(1+s*(a+s*(b+s*(c+s*d))))/r;
            double nx=(X-2*p*x*y-q*(r*r+2*x*x))/f;
            y=(Y-2*q*x*y-p*(r*r+2*y*y))/f;
            x=nx;
        }
        V v0{x,y,1};
        return v0+axis.cross(v0*w+axis.cross(v0))*2;
    }
};
struct Geometry {Cam cam[2];V led[2][16];};
static_assert(sizeof(Geometry)==134*8);
struct Tri {
    V mean;
    Basis frame;
    double u[3],v[3];
    bool set(V a,V b,V c){
        V n=(b-a).cross(c-a);
        if(n.len()<1e-10)return false;
        mean=(a+b+c)*(1./3);
        frame.x=(b-a).unit();frame.z=n.unit();frame.y=frame.z.cross(frame.x);
        V pts[]={a,b,c};
        for(int i=0;i<3;i++){
            V t=frame.inv(pts[i]-mean);u[i]=t.x;v[i]=t.y;
        }
        return true;
    }
    // Optimal proper rotation between two triangles is planar in their own bases.
    Pose align(const Tri &src)const{
        double A=0,B=0;
        for(int i=0;i<3;i++){
            A+=u[i]*src.u[i]+v[i]*src.v[i];
            B+=v[i]*src.u[i]-u[i]*src.v[i];
        }
        double k=1/sqrt(A*A+B*B);
        auto rotate=[&](V a){
            V b=src.frame.inv(a);
            return frame.apply({(A*b.x-B*b.y)*k,(B*b.x+A*b.y)*k,b.z});
        };
        Basis r{rotate({1,0,0}),rotate({0,1,0}),rotate({0,0,1})};
        return {r,mean-r.apply(src.mean)};
    }
};
struct Match {int id,idx[2];double error;};
struct Result {Pose pose;Match hits[16];int n;uint64_t used[2];double score,rms;bool solved;};
struct Pair {int i,j;V p;bool distinct(Pair b)const{return i!=b.i&&j!=b.j;}};
static int singleModel(const char*,const Result*);
struct Fit {
    const Geometry &g;
    V rays[2][64],dirs[2][64];
    int size[2];
    void score(Pose pose,const V *led,Result &best,std::vector<Result> &choices){
        Match candidates[16];
        int n=0;
        for(int h=0;h<16;h++){
            V pos=pose.r.apply(led[h])+pose.t;
            Match m{h,{},0};
            for(int e=0;e<2;e++){
                V direction=(pos-g.cam[e].t).unit();
                double high=-2;
                for(int j=0;j<size[e];j++){
                    double dot=direction.dot(dirs[e][j]);
                    if(dot>high){high=dot;m.idx[e]=j;}
                }
                if(high<=cos(3./236)){m.error=3;break;}
                m.error=fmax(m.error,236*acos(fmin(high,1.)));
            }
            if(m.error>=3)continue;
            int k=n++;
            while(k&&candidates[k-1].error>m.error){candidates[k]=candidates[k-1];--k;}
            candidates[k]=m;
        }
        Result r{};
        for(int i=0;i<n;i++){
            Match m=candidates[i];
            uint64_t a=1ULL<<m.idx[0],b=1ULL<<m.idx[1];
            if((a&r.used[0])||(b&r.used[1]))continue;
            r.used[0]|=a;r.used[1]|=b;r.hits[r.n++]=m;r.score+=3-m.error;
        }
        r.pose=pose;
        if(r.n>=4){
            bool found=false;
            for(auto &v:choices)if(v.used[0]==r.used[0]&&v.used[1]==r.used[1]){
                found=true;if(r.score>v.score)v=r;break;
            }
            if(!found)choices.push_back(r);
        }
        if(r.score>best.score)best=r;
    }
    bool refine(Result &r,const V *led){
        Pose &p=r.pose;
        for(int iter=0;iter<12;iter++){
            double M[6][7]={},sum=0;
            for(int k=0;k<r.n;k++)for(int e=0;e<2;e++){
                Match m=r.hits[k];
                V a=p.r.apply(led[m.id]),d=a+p.t-g.cam[e].t;
                double scale=1/d.len();
                V u=d*scale,err=u-dirs[e][m.idx[e]];
                sum+=err.dot(err);
                V J[]={{0,-a.z,a.y},{a.z,0,-a.x},{-a.y,a.x,0},{1,0,0},{0,1,0},{0,0,1}};
                for(V &v:J)v=(v-u*u.dot(v))*scale;
                for(int i=0;i<6;i++){
                    for(int j=0;j<6;j++)M[i][j]+=J[i].dot(J[j]);
                    M[i][6]-=J[i].dot(err);
                }
            }
            for(int i=0;i<6;i++){
                int k=i;
                for(int j=i+1;j<6;j++)if(fabs(M[j][i])>fabs(M[k][i]))k=j;
                if(fabs(M[k][i])<1e-12)return false;
                for(int j=i;j<=6;j++){double t=M[i][j];M[i][j]=M[k][j];M[k][j]=t;}
                double den=M[i][i];
                for(int j=i;j<=6;j++)M[i][j]/=den;
                for(int k2=0;k2<6;k2++)if(k2!=i){
                    double s=M[k2][i];
                    for(int j=i;j<=6;j++)M[k2][j]-=s*M[i][j];
                }
            }
            V w{M[0][6],M[1][6],M[2][6]},t{M[3][6],M[4][6],M[5][6]};
            if(w.dot(w)+t.dot(t)<1e-16){
                r.rms=236*sqrt(sum/(2*r.n));return isfinite(r.rms)&&r.rms<3;
            }
            auto turn=[&](V v){return v+w.cross(v+w.cross(v)*.5)*(1/(1+.25*w.dot(w)));};
            p.r={turn(p.r.x),turn(p.r.y),turn(p.r.z)};p.t=p.t+t;
        }
        return false;
    }
    const char *run(Result out[2]){
        std::vector<Result> choices[2];
        Pair pairs[256];
        int n=0;
        V delta=g.cam[1].t-g.cam[0].t;
        for(int i=0;i<size[0];i++)for(int j=0;j<size[1];j++){
            V x=rays[0][i],y=rays[1][j];
            double a=x.dot(x),b=x.dot(y),c=y.dot(y),den=a*c-b*b;
            if(den<=1e-12)continue;
            double l=(c*x.dot(delta)-b*y.dot(delta))/den;
            double r=(b*x.dot(delta)-a*y.dot(delta))/den;
            if(l<=0||r<=0)continue;
            V p=g.cam[0].t+x*l,q=g.cam[1].t+y*r;
            if((p-q).len()>=.012*fmin(l,r))continue;
            if(n==256)return "pair capacity";
            pairs[n++]={i,j,(p+q)*.5};
        }
        // Handler2 mirrors Handler1, so their edge lengths are identical.
        double dist[16][16],limit=0;
        for(int i=0;i<16;i++)for(int j=0;j<16;j++){
            double d=(g.led[0][i]-g.led[0][j]).len();
            dist[i][j]=d;limit=fmax(limit,d+.008);
            if(fabs((g.led[1][i]-g.led[1][j]).len()-d)>1e-9)return "model mismatch";
        }
        for(int i=0;i<n;i++)for(int j=i+1;j<n;j++){
            Pair a=pairs[i],b=pairs[j];
            double ab=(a.p-b.p).len();
            if(!a.distinct(b)||ab>limit)continue;
            for(int k=j+1;k<n;k++){
                Pair c=pairs[k];
                double ac=(a.p-c.p).len(),bc=(b.p-c.p).len();
                if(!a.distinct(c)||!b.distinct(c)||ac>limit||bc>limit)continue;
                Tri dst;
                if(!dst.set(a.p,b.p,c.p))continue;
                for(int x=0;x<16;x++)for(int y=0;y<16;y++){
                    if(x==y||fabs(dist[x][y]-ab)>=.008)continue;
                    for(int z=0;z<16;z++){
                        if(x==z||y==z||fabs(dist[x][z]-ac)>=.008||fabs(dist[y][z]-bc)>=.008)continue;
                        for(int h=0;h<2;h++){
                            auto led=g.led[h];Tri src;
                            if(src.set(led[x],led[y],led[z]))score(dst.align(src),led,out[h],choices[h]);
                        }
                    }
                }
            }
        }
        for(int h=0;h<2;h++)out[h].solved=out[h].n>=4&&refine(out[h],g.led[h]);
        if(out[0].n<4||out[1].n<4)return "insufficient";
        if((out[0].used[0]&out[1].used[0])||(out[0].used[1]&out[1].used[1])){
            // Preserve a decisive single-hand match and require disjoint blobs in both eyes.
            const int fixed=singleModel("shared",out);
            double bestSum=0;
            Result *L=nullptr,*R=nullptr;
            for(auto &l:choices[0])for(auto &r:choices[1]){
                Result &kept=fixed==0?l:r;
                if(fixed>=0&&(kept.used[0]!=out[fixed].used[0]||kept.used[1]!=out[fixed].used[1]))continue;
                if((l.used[0]&r.used[0])||(l.used[1]&r.used[1]))continue;
                if(l.score+r.score>bestSum){bestSum=l.score+r.score;L=&l;R=&r;}
            }
            if(!L)return "shared";
            if(!refine(*L,g.led[0])||!refine(*R,g.led[1]))return "shared";
            // If one solved ring explains the entire union in both cameras,
            // splitting its pixels cannot establish a second controller.
            for(int h=0;h<2;h++){
                const Result &one=out[h],&other=out[1-h];
                if(!one.solved)continue;
                const uint64_t extra0=(L->used[0]|R->used[0])&~one.used[0];
                const uint64_t extra1=(L->used[1]|R->used[1])&~one.used[1];
                if(extra0||extra1){
                    // A nested rival has no independent pixels. Splitting the
                    // stronger ring still needs four new stereo observations.
                    if((other.used[0]&~one.used[0])||(other.used[1]&~one.used[1])||
                       __builtin_popcountll(extra0)>=4||__builtin_popcountll(extra1)>=4||
                       one.n<=other.n||one.score<=other.score)continue;
                }
                if(one.n>other.n&&one.score>other.score)
                    return h==0?"partition1":"partition2";
                return "shared";
            }
            L->solved=R->solved=true;
            out[0]=*L;out[1]=*R;
        }
        if(!out[0].solved||!out[1].solved)return "refine";
        return "candidate";
    }
};
// Independent single-model evidence only. Never promote a shared fit to dual success.
static int singleModel(const char *status,const Result r[2]){
    if(!strcmp(status,"partition1"))return 0;
    if(!strcmp(status,"partition2"))return 1;
    if(!strcmp(status,"insufficient")){
        if(r[0].solved&&r[1].n<4)return 0;
        if(r[1].solved&&r[0].n<4)return 1;
    }
    if(!strcmp(status,"shared")&&r[0].solved&&r[1].solved){
        for(int h=0;h<2;h++){
            const Result &a=r[h],&b=r[1-h];
            if(a.n>b.n&&a.score>b.score&&a.rms<b.rms)return h;
        }
    }
    return -1;
}
#ifndef REPLAY
#include "HandTrack.h"
#endif
#ifdef REPLAY
int main(){
    Geometry g;
    FILE *f=fopen("optical.bin","rb");
    if(!f||fread(&g,sizeof g,1,f)!=1||fgetc(f)!=EOF)return 1;
    fclose(f);
    Fit fit{g,{}, {},{}};
    long long last=0,stamp;int e,k;double x,y;
    for(;;){
        int rc=scanf("%lld%d%d%lf%lf",&stamp,&e,&k,&x,&y);
        if(rc!=EOF&&rc!=5)return 2;
        if(last&&(rc==EOF||stamp!=last)){
            Result results[2]={};
            clock_t begin=clock();
            const char *status=fit.run(results);
            printf("%lld %s %.3f ms\n",last,status,1000.*(clock()-begin)/CLOCKS_PER_SEC);
            if(strcmp(status,"candidate")||singleModel(status,results)!=-1)return 3;
            for(auto &r:results){
                for(int i=0;i<r.n;i++)printf("%d ",r.hits[i].id);
                printf("rms %.6f\n",r.rms);
                auto print=[](V v){printf("%.7f %.7f %.7f\n",v.x,v.y,v.z);};
                print(r.pose.t);print(r.pose.r.x);print(r.pose.r.y);print(r.pose.r.z);
            }
            fit.size[0]=fit.size[1]=0;
        }
        if(rc==EOF)break;
        if(e<0||e>1||k!=fit.size[e]||k>=64)return 4;
        last=stamp;fit.size[e]++;
        V d=g.cam[e].ray(x,y);
        fit.rays[e][k]=d;fit.dirs[e][k]=d.unit();
    }
    return last?0:5;
}
#endif
#if defined(__ANDROID__) && !defined(POINT_REPLAY)
#ifndef REPLAY
#include <jni.h>
#include "HandJni.h"
extern "C" JNIEXPORT jint JNICALL Java_dev_pulsar_vr_HandRun_stateSize(JNIEnv*,jclass){
    return 2*sizeof(OpticalHistory);
}
extern "C" JNIEXPORT jstring JNICALL Java_dev_pulsar_vr_HandRun_fit(
    JNIEnv *env,jclass,jbyteArray geometry,jfloatArray left,int nl,jfloatArray right,int nr,jlong stamp,jbyteArray state,jbyteArray observations){
    hc::Observation obs[2]={};
    float xy[2][128];
    static const OpticalHistory OpticalHistoryZero[2]={};
    OpticalHistory past[2];
    if(env->GetArrayLength(state)!=sizeof past)return env->NewStringUTF("state size");
    env->GetByteArrayRegion(state,0,sizeof past,(jbyte*)past);
    if(env->ExceptionCheck())return nullptr;
    env->SetByteArrayRegion(state,0,sizeof past,(jbyte*)OpticalHistoryZero);
    if(env->ExceptionCheck())return nullptr;
    Geometry g;
    if(env->GetArrayLength(geometry)!=sizeof g)return env->NewStringUTF("geometry size");
    env->GetByteArrayRegion(geometry,0,sizeof g,(jbyte*)&g);
    if(env->ExceptionCheck())return nullptr;
    Fit fit{g,{},{},{nl,nr}};
    for(int e=0;e<2;e++){
        int n=fit.size[e];
        if(n<0||n>64)return env->NewStringUTF("blob capacity");
        env->GetFloatArrayRegion(e?right:left,0,2*n,xy[e]);
        if(env->ExceptionCheck())return nullptr;
        for(int i=0;i<n;i++){
            V d=g.cam[e].ray(xy[e][2*i],xy[e][2*i+1]);
            if(!isfinite(d.len()))return env->NewStringUTF("bad ray");
            fit.rays[e][i]=d;fit.dirs[e][i]=d.unit();
        }
    }
    Result result[2]={};
    const char *status=fit.run(result);
    int only=trackedSingle(status,result,past);
    if(only<0&&strcmp(status,"candidate"))return env->NewStringUTF(status);
    char buf[2048]="candidate";
    if(only>=0)snprintf(buf,sizeof buf,"%s single%d",status,only+1);
    for(int h=0;h<2;h++){
        if(only>=0&&h!=only)continue;
        Result &r=result[h];
        int mask=0;
        for(int i=0;i<r.n;i++)mask|=1<<r.hits[i].id;
        size_t pos=strlen(buf);
        snprintf(buf+pos,sizeof buf-pos," %d %.5f",mask,r.rms);
        for(V v:(V[4]){r.pose.t,r.pose.r.x,r.pose.r.y,r.pose.r.z}){
            pos=strlen(buf);
            snprintf(buf+pos,sizeof buf-pos," %.7g %.7g %.7g",v.x,v.y,v.z);
        }
    }
    for(int h=0;h<2;h++){
        if(only>=0&&h!=only){past[h]={};continue;}
        const char *mode=trackHand(past[h],fit,result[h],h,stamp);
        size_t pos=strlen(buf);
        snprintf(buf+pos,sizeof buf-pos," T%d %s",h+1,mode);
        // A seed has no temporal evidence. Retain raw diagnostics but do not
        // publish a tracked pose until a second frame confirms common LEDs.
        if(!past[h].stamp||!strcmp(mode,"seed"))continue;
        Pose p=past[h].output;
        hc::pack(obs[h],p,result[h],xy[0],xy[1]);
        for(V v:(V[4]){p.t,p.r.x,p.r.y,p.r.z}){
            pos=strlen(buf);
            snprintf(buf+pos,sizeof buf-pos," %.12g %.12g %.12g",v.x,v.y,v.z);
        }
    }
    env->SetByteArrayRegion(observations,0,sizeof obs,(jbyte*)obs);
    if(env->ExceptionCheck())return nullptr;
    env->SetByteArrayRegion(state,0,sizeof past,(jbyte*)past);
    if(env->ExceptionCheck())return nullptr;
    return env->NewStringUTF(buf);
}
#endif
#endif
