#include "HandRef.h"
// .82 VioUpdate passes H at sp+0xc8 and keeps V immediately before it at sp+0xb0.
// The original FeatureJacbian fills H and the residual before the LLT solve.
struct Matrix {float *data;long rows,cols;};
static_assert(sizeof(Matrix)==24);
extern "C" void FeatureJacbian(void*,void*,Matrix*,Matrix*,const void*,bool);

static bool translation(const Matrix &h,Matrix &v){
    const long n=h.rows;
    // Two eyes, at most 16 matches each, two coordinates per observation.
    if(n<6||n>64||n%2||v.rows!=n||v.cols!=n)return false;
    double q[3][64];
    for(int j=0;j<3;j++){
        for(int i=0;i<n;i++)q[j][i]=h.data[(3+j)*n+i];
        for(int k=0;k<j;k++){
            double dot=0;
            for(int i=0;i<n;i++)dot+=q[k][i]*q[j][i];
            for(int i=0;i<n;i++)q[j][i]-=dot*q[k][i];
        }
        double sum=0;
        for(int i=0;i<n;i++)sum+=q[j][i]*q[j][i];
        if(!(sum>0&&__builtin_isfinite(sum)))return false;
        double scale=1/__builtin_sqrt(sum);
        for(int i=0;i<n;i++)q[j][i]*=scale;
    }
    for(int j=0;j<n;j++)for(int i=0;i<=j;i++){
        double p=q[0][i]*q[0][j]+q[1][i]*q[1][j]+q[2][i]*q[2][j];
        float x=(float)((i==j?9.:0.)-6*p);
        v.data[j*n+i]=v.data[i*n+j]=x;
    }
    return true;
}
extern "C" __attribute__((section(".weight"))) void weightedFeature(
        void *update,void *head,Matrix *r,Matrix *h,const void *gyro,bool extended){
    FeatureJacbian(update,head,r,h,gyro,extended);
    if(!extended)return;
    auto *v=reinterpret_cast<Matrix*>(reinterpret_cast<unsigned char*>(h)-24);
    if(h->cols!=55||!translation(*h,*v)){
        static_cast<hc::HeadRef*>(head)->failed=true;
        return;
    }
    // Both trackers use the same calibrated stereo rig. Do not estimate
    // separate camera extrinsics from each hand (.82 columns 37..48).
    for(long i=37*h->rows;i<49*h->rows;i++)h->data[i]=0;
}
