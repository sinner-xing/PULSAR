// .82 H 1424b4..142520. One isolated whole-image FindBlob, no controller state.
typedef struct {uintptr_t begin,end,cap;} BlobVector;
typedef BlobVector (*FindBlob)(void*,void*,const BlobVector*,const BlobVector*,const BlobVector*,int);
typedef void (*ObjectOp)(void*);
typedef void (*MatInit)(void*,int,int,int,void*,size_t);
JNIEXPORT jint JNICALL Java_dev_pulsar_vr_KitStream_blobs(JNIEnv *env,jclass cls,jbyteArray pixels,jlong stamp,jint eye,jfloatArray points,jfloatArray quality){
    if((*env)->GetArrayLength(env,pixels)!=640*480)return -1;
    if(quality&&(!points||(*env)->GetArrayLength(env,quality)!=64*4))return -1;
    void *lib=dlopen(modules[1].file,RTLD_NOW|RTLD_LOCAL);
    if(!lib){LOG("Optical dlopen %s",dlerror());return -2;}
    void *entry=dlsym(lib,modules[1].symbol);
    ObjectOp dispose=(ObjectOp)dlsym(lib,"_ZdlPv");
    Dl_info info;
    int count=-3;
    if(!entry||!dispose||!dladdr(entry,&info))goto done;
    uintptr_t base=(uintptr_t)info.dli_fbase;
    if((uintptr_t)entry!=base+0x14ba4c)goto done;
    const uintptr_t *table=((const uintptr_t *(*)(void))entry)();
    if((uintptr_t)table!=base+modules[1].slots[0])goto done;
    for(int i=1;i<22;i++){
        uintptr_t rva=modules[1].slots[i];
        if(table[i]!=(rva?base+rva:0))goto done;
    }
    jbyte *data=(*env)->GetByteArrayElements(env,pixels,NULL);
    if(!data)goto done;
    _Alignas(16) unsigned char camera[0xf0],mat[0x60];
    ((ObjectOp)(base+0x1412f4))(camera);
    ((MatInit)(base+0x2409a0))(mat,480,640,0,data,640);
    void *refine;
    memcpy(&refine,camera+0x78,8);
    // H 13c38c: two invalid projections, no detector boxes. Zero rectangles request the full image.
    int rect[8]={0};
    BlobVector rois={(uintptr_t)rect,(uintptr_t)(rect+8),(uintptr_t)(rect+8)};
    BlobVector empty={0};
    BlobVector out=((FindBlob)(base+0x15c0b0))(refine,mat,&rois,&empty,&empty,0);
    float coords[128],stats[64*4];
    count=0;
    for(uintptr_t p=out.end;p!=out.begin;){
        p-=0x98;
        float xy[2];
        memcpy(xy,(void*)p,sizeof xy);
        if(!isfinite(xy[0])||!isfinite(xy[1])||xy[0]<0||xy[0]>=640||xy[1]<0||xy[1]>=480)count=-4;
        else if(count>=0){
            if(points&&count<64)memcpy(coords+count*2,xy,8);
            if(quality&&count<64){
                // .82 PixelBlob before destruction. Keep the same index as xy.
                float *dst=stats+4*count;
                memcpy(dst,(const void*)(p+0x14),8);   // area, max depth
                memcpy(dst+2,(const void*)(p+0x3c),4); // mean intensity
                dst[3]=*(const unsigned char*)(p+0x40);
            }
            if(stamp)LOG("BPoint %lld %d %d %.4f %.4f",(long long)stamp,eye,count,xy[0],xy[1]);
            count++;
        }
        ((ObjectOp)(base+0x13f24c))((void*)p);
    }
    if(points&&count>0&&count<=64)(*env)->SetFloatArrayRegion(env,points,0,2*count,coords);
    if(quality&&count>0&&count<=64)(*env)->SetFloatArrayRegion(env,quality,0,4*count,stats);
    if(out.begin)dispose((void*)out.begin);
    ((ObjectOp)(base+0x240f54))(mat);
    ((ObjectOp)(base+0x141c2c))(camera);
    (*env)->ReleaseByteArrayElements(env,pixels,data,JNI_ABORT);
done:
    if(dlclose(lib))return -5;
    return count;
}
