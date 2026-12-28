// .82 bfab0, bfec0 and c01d8. Packet metadata remains live until module destruction.
#include <math.h>
#include <time.h>
#include <errno.h>
typedef struct {
    uint64_t ns;
    uint32_t end, exposureUs;
    unsigned char planes[2][640*480];
} StereoInput;
typedef struct {
    Packet packet, eye[2];
    _Alignas(8) unsigned char group[120], image[2][96];
    StereoInput *input;
} StereoFrame;
_Static_assert(sizeof(StereoInput)==614416,"stereo input layout");

static void prepareFrame(StereoFrame *frame,StereoInput *in,uint32_t id) {
    frame->input=in;
    frame->packet=(Packet){.tag="fmt:yuv@res:480p@rot:0@fmt:preyuv@res:480p@rot:0@fmt:feature@fmt:depth@rot:0",
        .size=120,.ns=in->ns,.body=frame->group};
    uint32_t header[]={2,2,0x101};
    memcpy(frame->group,header,sizeof header);
    for (int j=0;j<2;j++) {
        unsigned char *body=frame->image[j];
        Packet *eye=&frame->eye[j];
        *eye=(Packet){.tag="fmt:yuv@res:480p@rot:0",.size=96,.ns=in->ns,.body=body};
        memcpy(frame->group+16+j*8,&eye,8);
        uint32_t shape[]={307296,640,480,640,id};
        double time=in->ns/1e9, exposure=in->exposureUs/1e6;
        unsigned char *plane=in->planes[j];
        memcpy(body,shape,sizeof shape);
        memcpy(body+40,&time,8);
        memcpy(body+56,&exposure,8);
        memcpy(body+72,&plane,8);
    }
}

static int waitFrame(uint64_t ns) {
    struct timespec wait={(time_t)(ns/1000000000), (long)(ns%1000000000)};
    return nanosleep(&wait,NULL)==0 ? 0 : errno;
}

static uint64_t traceClock(void){
    struct timespec ts;
    return clock_gettime(CLOCK_MONOTONIC,&ts)==0?(uint64_t)ts.tv_sec*1000000000+ts.tv_nsec:0;
}
static int awaitStereo(Session *s,int index){
    int ready=s->await(s->source,index);
    if(ready==-1)s->manualEnd=1;
    else if(ready!=1)s->waitError=EIO;
    return ready==1;
}

static void streamStereo(Session *s,Context *ctx,const uintptr_t *table,void *obj,
        unsigned char *data,Packet *packets,StereoFrame *frames,size_t total) {
    s->start=((Action)table[7])(obj);
    if (s->start) return;
    s->started=1;
    double last=0;
    for (size_t f=0;s->continuous || f<total;f++) {
        StereoFrame *frame=&frames[f%total];
        if(s->await){
            if(!awaitStereo(s,(int)f))goto stop;
            prepareFrame(frame,frame->input,(uint32_t)f+1);
        }
        size_t base=s->await?s->submitted:0;
        uint64_t lastImu=0;
        while (s->submitted<frame->input->end) {
            if (__atomic_load_n(&ctx->unexpected,__ATOMIC_RELAXED)) goto stop;
            size_t i=s->submitted++ - base;
            Packet *p=&packets[i];
            *p=(Packet){.tag="fmt:imu",.size=32,.body=data+40*i+8};
            memcpy(&p->ns,data+40*i,8);
            lastImu=p->ns;
            s->push=((Exchange)table[14])(obj,p);
            if (s->push) goto failed;
        }
        if (__atomic_load_n(&ctx->unexpected,__ATOMIC_RELAXED)) goto stop;
        uint64_t begin=s->trace?traceClock():0;
        s->imagePush=((Exchange)table[14])(obj,&frame->packet);
        if (s->imagePush) goto failed;
        uint64_t pushed=s->trace?traceClock():0;
        s->images++;
        // A bridge can query before it acquires the next A slot.
        size_t next=f+1<total?f+1:f;
        if(s->awaitQuery && (s->continuous || f+1<total)){
            int ready=s->awaitQuery(s->source,frame->packet.ns);
            if(ready==-1){s->manualEnd=1;goto stop;}
            if(ready!=1){s->waitError=EIO;goto stop;}
        } else if(s->await && (s->continuous || f+1<total)){
            if(!awaitStereo(s,(int)f+1))goto stop;
        } else s->waitError=waitFrame(frames[next].packet.ns-frames[next-1].packet.ns);
        if (s->waitError || __atomic_load_n(&ctx->unexpected,__ATOMIC_RELAXED)) goto stop;
        unsigned char *out=s->records[0];
        memset(out,0,56);
        float identity=1;
        memcpy(out+28,&identity,4);
        out[48]=1;
        Packet q={.tag="fmt:pose@org:slam",.size=56,.ns=frame->packet.ns,.body=out};
        s->queried=1;
        uint64_t querying=s->trace?traceClock():0;
        s->query=((Exchange)table[15])(obj,&q);
        unsigned char *row=NULL;
        if(s->trace){
            uint64_t stamps[]={traceClock(),q.ns,pushed-begin,0};
            stamps[3]=stamps[0]-querying;
            row=s->trace+8+(f%2048)*96;
            memcpy(row,stamps,32);
            memcpy(row+32,&s->query,4);
            memcpy(row+40,out,56);
            uint64_t count=f+1;
            memcpy(s->trace,&count,8);
        }
        if (s->query) {
            s->misses++;
            if(row) memset(row+36,0,4);
            if(s->observe && !s->observe(s->source,(int)f,frame->packet.ns,NULL)){
                s->waitError=EIO;
                goto stop;
            }
            continue;
        }
        memcpy(&s->slamSeconds,out,8);
        uint32_t status[2];
        float v[7];
        memcpy(status,out+8,8);
        memcpy(v,out+16,28);
        double norm=0;
        for (int j=3;j<7;j++) norm+=(double)v[j]*v[j];
        int finite=isfinite(s->slamSeconds);
        for (int j=0;j<7;j++) finite=finite && isfinite(v[j]);
        if (!finite) s->badNumbers++;
        int valid=finite && s->slamSeconds>last &&
            status[0] && status[1] && out[48] && fabs(norm-1)<=0.001;
        for (int j=0;j<7;j++)
            if (fabs(v[j])>(j<3?100:1) || (j<3 && v[j]==0)) valid=0;
        if (valid) { s->valid++; last=s->slamSeconds; }
        else s->invalid++;
        if(row)memcpy(row+36,&valid,4);
        if(s->observe && !s->observe(s->source,(int)f,frame->packet.ns,valid?v:NULL)){
            s->waitError=EIO;
            goto stop;
        }
        // Ordinary and predicted poses must come from the same A query.
        float future[7];
        const float *prediction=NULL;
        if(valid && (row||s->pose) && s->await){
            unsigned char *pred=s->records[1];
            memset(pred,0,56);
            memcpy(pred+28,&identity,4);
            pred[48]=1;
            Packet target={.tag="fmt:predictpose@org:slam",.size=56,
                .ns=lastImu,.body=pred};
            int rc=((Exchange)table[15])(obj,&target);
            if(rc){s->predictErrors++;s->predictRc=rc;}
            else{
                double ts;
                memcpy(&ts,pred,8);
                memcpy(status,pred+8,8);
                memcpy(future,pred+16,28);
                norm=0;
                for(int j=3;j<7;j++)norm+=(double)future[j]*future[j];
                finite=isfinite(ts);
                for(int j=0;j<7;j++)finite=finite && isfinite(future[j]);
                if(!finite || ts<=s->predictSeconds || !status[0] || !status[1] ||
                        !pred[48] || fabs(norm-1)>0.001)s->predictInvalid++;
                else {s->predictSeconds=ts;s->predicted++;prediction=future;}
                if(s->predicted+s->predictInvalid==1)
                    LOG("Predict target=%llu ts=%.9f state=%u/%u flag=%u norm2=%g",
                        (unsigned long long)target.ns,ts,status[0],status[1],pred[48],norm);
            }
        }
        if(valid && s->pose && !s->pose(s->source,q.ns,v,lastImu,prediction)){
            s->waitError=EIO;
            goto stop;
        }
    }
    goto stop;
failed:
    s->failures++;
    s->firstFailure=s->submitted;
    s->firstError=s->imagePush?s->imagePush:s->push;
stop:
    s->stop=((Action)table[10])(obj);
}
