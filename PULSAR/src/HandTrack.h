// Per-run, per-model optical history. No cross-session or lost-hand integration.
struct OpticalHistory {
    int64_t stamp;
    bool confirmed;
    Result raw;
    Pose output;
    V dirs[2][64];
};
static int ledMask(const Result &r){
    int bits=0;
    for(int i=0;i<r.n;i++)bits|=1<<r.hits[i].id;
    return bits;
}
// For a single continuing ring, compare LED identity as well as fit error.
// Do not affect the joint partition search, a first sighting or a failed fit.
static inline int trackedSingle(const char *status,const Result r[2],const OpticalHistory past[2]){
    if(strcmp(status,"shared"))return singleModel(status,r);
    if(!r[0].solved||!r[1].solved)return -1;
    for(int h=0;h<2;h++){
        const Result &a=r[h],&b=r[1-h];
        if(a.n<b.n||a.score<=b.score)continue;
        if(a.n>b.n&&a.rms<b.rms)return h;
        if(a.n==b.n&&a.rms>=b.rms)continue;
        if(past[h].confirmed&&!past[1-h].stamp){
            int ids=ledMask(past[h].raw);
            if((ledMask(a)&ids)==ids)return h;
        }
    }
    return -1;
}
static bool refitCommon(Fit &fit,Result &r,int bits,int h){
    int n=0;
    for(int k=0;k<r.n;k++)if(bits&(1<<r.hits[k].id))r.hits[n++]=r.hits[k];
    r.n=n;
    return n>=4&&fit.refine(r,fit.g.led[h]);
}
static const char *trackHand(OpticalHistory &past,Fit &fit,const Result &r,int h,int64_t stamp){
    if(stamp<=past.stamp){past={};return "time";}
    Pose pose=r.pose;
    const char *mode="seed";
    if(past.stamp){
        Result a=past.raw,b=r;
        int shared=ledMask(a)&ledMask(b);
        mode="same";
        if(ledMask(a)!=ledMask(b)){
            if(__builtin_popcount((unsigned)shared)<4){past={};return "few";}
            Fit prior{fit.g,{},{},{}};
            memcpy(prior.dirs,past.dirs,sizeof prior.dirs);
            if(!refitCommon(prior,a,shared,h)||!refitCommon(fit,b,shared,h)){
                past={};return "refit";
            }
            mode="common";
        }
        // Propagate only the common-ID change. Decay the absolute discrepancy
        // with a one-A-frame time constant (15 Hz), using actual camera time.
        double keep=exp(-15.*(stamp-past.stamp)*1e-9);
        auto move=[&](V v){return b.pose.r.apply(a.pose.r.inv(v));};
        pose.t=r.pose.t+(past.output.t+b.pose.t-a.pose.t-r.pose.t)*keep;
        // Blend in SO(3) by exponentiating the relative rotation's axis-angle.
        Basis old=past.output.r,raw=r.pose.r;
        Basis d{raw.inv(move(old.x)),raw.inv(move(old.y)),raw.inv(move(old.z))};
        V axis{d.y.z-d.z.y,d.z.x-d.x.z,d.x.y-d.y.x};
        double s=axis.len(),c=d.x.x+d.y.y+d.z.z-1;
        if(s<1e-12&&c<0){past={};return "ambiguous";}
        if(s>=1e-12){
            axis=axis*(1/s);
            double phi=atan2(s,c)*keep;
            auto turn=[&](V v){
                return raw.apply(v*cos(phi)+axis.cross(v)*sin(phi)+axis*(axis.dot(v)*(1-cos(phi))));
            };
            pose.r={turn({1,0,0}),turn({0,1,0}),turn({0,0,1})};
        }
    }
    past.confirmed=past.stamp!=0;
    past.stamp=stamp;past.raw=r;past.output=pose;
    memcpy(past.dirs,fit.dirs,sizeof past.dirs);
    return mode;
}
