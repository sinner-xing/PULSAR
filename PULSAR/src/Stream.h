// .82 ARM64 IMU-only session. The caller owns records and packets through Destroy.
#include <stddef.h>
typedef struct {
    char tag[256];
    uint64_t size, ns;
    void *body, *owner;
} Packet;
_Static_assert(sizeof(Packet)==0x120 && offsetof(Packet,body)==0x110,"HxrAlgorithmData");
typedef struct {
    _Alignas(8) unsigned char records[2][0x54];
    uint64_t ns;
    double slamSeconds;
    unsigned char *trace;
    int (*await)(void *,int);
    int (*awaitQuery)(void *,uint64_t);
    void *source;
    int (*pose)(void *,uint64_t,const float *,uint64_t,const float *);
    int (*observe)(void *,int,uint64_t,const float *);
    int start, push, firstError, query, stop;
    int imagePush, waitError, manualEnd, continuous;
    size_t predicted, predictErrors, predictInvalid;
    double predictSeconds;
    int predictRc;
    size_t images, misses, valid, invalid, badNumbers;
    size_t submitted, failures, firstFailure;
    int started, queried, invalidVector;
} Session;
typedef int (*Action)(void *);
typedef int (*Exchange)(void *,Packet *);

static size_t bodySize(int module) {
    static const size_t lengths[]={0x20,0x38,0x30};
    return lengths[module];
}

static void streamImu(Session *s, Context *ctx, const uintptr_t *table, void *obj,
                      unsigned char *input, Packet *packets, size_t count) {
    int m=ctx->index;
    size_t size=bodySize(m);
    s->start=((Action)table[0x38/8])(obj);
    if (s->start) return;
    s->started=1;
    for (size_t i=0;i<count;i++,input+=8+size) {
        if (__atomic_load_n(&ctx->unexpected,__ATOMIC_RELAXED)) break;
        Packet *p=&packets[i];
        strcpy(p->tag,m==0 ? "fmt:imu" : "fmt:imu@org:controller");
        p->size=size;
        memcpy(&p->ns,input,8);
        p->body=input+8;
        s->push=((Exchange)table[0x70/8])(obj,p);
        s->submitted++;
        if (s->push!=0) {
            if (!s->failures) { s->firstFailure=i+1; s->firstError=s->push; }
            s->failures++;
            LOG("Push #%zu rc=%d",i+1,s->push);
            // C 152a4..15334 can return -1 before checking the input tag.
            // Preserve these failures in the result even if later calls succeed.
            if (m!=2 || i>=7 || s->push!=-1) break;
        }
    }
    if (m==0 && s->submitted==count && !s->failures && !__atomic_load_n(&ctx->unexpected,__ATOMIC_RELAXED)) {
        Packet q={.tag="fmt:pose@org:slam",.size=0x38,.ns=packets[count-1].ns,.body=s->records[0]};
        s->queried=1;
        s->query=((Exchange)table[0x78/8])(obj,&q);
        memcpy(&s->slamSeconds,s->records[0],8);
    }
    if (m==2 && s->submitted==count && !s->push && !__atomic_load_n(&ctx->unexpected,__ATOMIC_RELAXED)) {
        unsigned char *base=(unsigned char *)&s->records;
        unsigned char *vector[]={base,base+sizeof s->records,base+sizeof s->records};
        Packet q={.tag="fmt:pose@org:vr3dof",.size=sizeof vector,.body=vector};
        s->queried=1;
        s->query=((Exchange)table[0x78/8])(obj,&q);
        s->ns=q.ns;
        s->invalidVector=vector[0]!=base || vector[1]!=base+sizeof s->records || vector[2]!=vector[1];
    }
    s->stop=((Action)table[0x50/8])(obj);
}
