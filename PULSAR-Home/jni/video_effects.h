#pragma once
#include <cstring>
#include "cv10_optics.h"
#include "fsr1.h"
#include "screen_depth.h"
#include "video_policy.h"

namespace ph {
struct VideoTexture {
    GLuint id = 0;
    int w = 0, h = 0;
    GLenum fmt = 0;
    bool mipped = false;
    uint64_t mipSeq = 0;
    void clear() {
        glDeleteTextures(1, &id);
        *this = {};
    }
    bool ensure(int width, int height, GLenum format = GL_RGBA8, bool mip = false) {
        if (id && w == width && h == height && fmt == format && mipped == mip) return false;
        clear();
        w = width;
        h = height;
        fmt = format;
        mipped = mip;
        mipSeq = 0;
        glGenTextures(1, &id);
        glBindTexture(GL_TEXTURE_2D, id);
        const int levels = mip ? std::min(5,1+int(std::log2(std::max(w,h)))) : 1;
        glTexStorage2D(GL_TEXTURE_2D, levels, format, w, h);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAX_LEVEL, levels-1);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, mip ? GL_LINEAR_MIPMAP_LINEAR : GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        return true;
    }
};

static bool videoTarget(GLuint tex, int w, int h, bool verify = false) {
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0);
    glViewport(0,0,w,h);
    return !verify || glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE;
}

static bool videoProgram(GLuint& program, const char* src) {
    program = linkProgram(kWarpVertShader, src);
    GLint ok = 0;
    glGetProgramiv(program, GL_LINK_STATUS, &ok);
    return ok;
}

// 1/2-resolution per-eye clamped R8 luma downsample (hardware bilinear gives a 2x2 box filter in 1 tap).
static constexpr const char* kVideoLuma = R"GLSL(#version 300 es
precision highp float;
precision highp sampler2D;
uniform sampler2D src;
uniform vec2 grid;
in vec2 vUv;
out vec4 frag;
void main(){
    vec2 px = 1.0/vec2(textureSize(src,0));
    vec2 origin = min(floor(vUv*grid),grid-1.0)/grid;
    vec2 lo = origin+.5*px;
    vec2 hi = origin+1.0/grid-.5*px;
    vec3 c = textureLod(src,clamp(vUv,lo,hi),0.0).rgb;
    frag = vec4(dot(c,vec3(.299,.587,.114)),0.0,0.0,1.0);
}
)GLSL";

// One block per ~16x16 source pixels, computed on 1/2-res R8 luma with cached
// reference taps, static early-exit, and 0.5-luma-px (=1 source-px) refinement.
static constexpr const char* kVideoFlow = R"GLSL(#version 300 es
precision highp float;
precision highp sampler2D;
uniform sampler2D a,b;
uniform vec2 grid,srcScale;
in vec2 vUv;
out vec4 frag;
vec2 lo, hi, px;
vec2 pts[9];
float refLuma[9];
float cost(vec2 delta){
    float e = 0.0;
    vec2 off = delta*px;
    for(int i=0;i<9;++i){
        e += abs(refLuma[i] - textureLod(b,clamp(pts[i]+off,lo,hi),0.0).r);
    }
    return e*(1.0/9.0);
}
void main(){
    px = 1.0/vec2(textureSize(a,0));
    vec2 origin = min(floor(vUv*grid),grid-1.0)/grid;
    lo = origin+.5*px;
    hi = origin+1.0/grid-.5*px;
    int idx = 0;
    for(int y=-1;y<=1;++y) for(int x=-1;x<=1;++x){
        vec2 p = clamp(vUv + vec2(float(x),float(y))*px*2.0, lo, hi);
        pts[idx] = p;
        refLuma[idx] = textureLod(a,p,0.0).r;
        ++idx;
    }
    vec2 best=vec2(0.0);
    float err=cost(best);
    if(err>0.005){
        // Probe axis candidates from the origin before local refinement.
        for(int stride=1;stride<=8;stride*=2) {
            for(int k=0;k<4;++k) {
                float d = float(stride) * ((k%2)==0 ? 1.0 : -1.0);
                vec2 offset = k<2 ? vec2(d,0.0) : vec2(0.0,d);
                float e=cost(offset);
                if(e<err){best=offset;err=e;}
            }
        }
        float stepPx = 4.0;
        for(int lvl=0;lvl<4 && err>0.004;++lvl){
            vec2 base=best;
            for(int y=-1;y<=1;++y) for(int x=-1;x<=1;++x){
                if(x==0 && y==0) continue;
                vec2 d=base+vec2(float(x),float(y))*stepPx;
                float e=cost(d);
                if(e<err){best=d;err=e;}
            }
            stepPx *= 0.5;
        }
    }
    vec2 srcBest = clamp(best*srcScale,vec2(-31.75),vec2(31.75));
    frag=vec4((srcBest+32.0)*(4.0/255.0),err,1.0);
}
)GLSL";

static constexpr const char* kVideoPhase = R"GLSL(#version 300 es
precision highp float;
precision highp sampler2D;
uniform sampler2D a,b,fwd,rev;
uniform vec2 grid,srcPx,scale;
uniform float t;
in vec2 vUv;
out vec4 frag;
void main(){
    vec2 p = clamp((vUv-.5)/scale+.5,0.0,1.0);
    vec2 origin = min(floor(p*grid),grid-1.0)/grid;
    vec2 end = origin+1.0/grid;
    vec2 halfBlock = .5/vec2(textureSize(fwd,0));
    vec2 block = clamp(p,origin+halfBlock,end-halfBlock);
    vec3 f=textureLod(fwd,block,0.0).rgb, r=textureLod(rev,block,0.0).rgb;
    vec2 df=f.xy*(255.0/4.0)-32.0, dr=r.xy*(255.0/4.0)-32.0;
    vec2 left=p-t*df*srcPx, right=p-(1.0-t)*dr*srcPx;
    vec2 margin=.5/vec2(textureSize(a,0))/scale;
    vec2 lo=origin+margin, hi=end-margin;
    // Reject occlusions, scene changes and inconsistent forward/backward vectors.
    if(any(lessThan(min(left,right),lo)) || any(greaterThan(max(left,right),hi)) ||
       max(f.z,r.z)>12.0/255.0 || length(df+dr)>2.0){
        vec2 center=(clamp(p,lo,hi)-.5)*scale+.5;
        frag=t<.5 ? textureLod(a,center,0.0) : textureLod(b,center,0.0);
    }else{
        frag=mix(textureLod(a,(left-.5)*scale+.5,0.0),textureLod(b,(right-.5)*scale+.5,0.0),t);
    }
}
)GLSL";

class VideoInterpolation {
    GLuint lumaProg = 0, flow = 0, phase = 0;
    GLint locLumaGrid = -1;
    GLint locFlowGrid = -1, locFlowScale = -1;
    GLint locPhaseGrid = -1, locPhaseSrcPx = -1, locPhaseScale = -1, locPhaseT = -1;
    VideoTexture fields[2], output, nearOutput;
    int64_t start = 0, period = 0, tick = -1;
    uint64_t gen = 0;
    static void bind(int unit, GLuint id) {
        glActiveTexture(GL_TEXTURE0+unit);
        glBindTexture(GL_TEXTURE_2D,id);
    }
    bool ensurePrograms() {
        if (flow) return true;
        if (!videoProgram(lumaProg, kVideoLuma) ||
            !videoProgram(flow, kVideoFlow) ||
            !videoProgram(phase, kVideoPhase)) return false;
        glUseProgram(lumaProg);
        glUniform1i(glGetUniformLocation(lumaProg, "src"), 0);
        locLumaGrid = glGetUniformLocation(lumaProg, "grid");
        glUseProgram(flow);
        glUniform1i(glGetUniformLocation(flow, "a"), 0);
        glUniform1i(glGetUniformLocation(flow, "b"), 1);
        locFlowGrid = glGetUniformLocation(flow, "grid");
        locFlowScale = glGetUniformLocation(flow, "srcScale");
        glUseProgram(phase);
        glUniform1i(glGetUniformLocation(phase, "a"), 0);
        glUniform1i(glGetUniformLocation(phase, "b"), 1);
        glUniform1i(glGetUniformLocation(phase, "fwd"), 2);
        glUniform1i(glGetUniformLocation(phase, "rev"), 3);
        locPhaseGrid = glGetUniformLocation(phase, "grid");
        locPhaseSrcPx = glGetUniformLocation(phase, "srcPx");
        locPhaseScale = glGetUniformLocation(phase, "scale");
        locPhaseT = glGetUniformLocation(phase, "t");
        return glGetError() == GL_NO_ERROR;
    }
    bool render(VideoTexture& dst, GLuint a, GLuint b, int width, int height,
                float sx, float sy, GLenum fmt, bool mip = false) {
        glActiveTexture(GL_TEXTURE0);
        const bool created = dst.ensure(width,height,fmt,mip);
        if (!videoTarget(dst.id,width,height,created)) return false;
        glUniform2f(locPhaseScale,sx,sy);
        bind(0,a); bind(1,b);
        glDrawArrays(GL_TRIANGLES,0,3);
        dst.mipSeq = 0;
        return !created || glGetError() == GL_NO_ERROR;
    }
public:
    void clear() {
        if (lumaProg) glDeleteProgram(lumaProg);
        if (flow) glDeleteProgram(flow);
        if (phase) glDeleteProgram(phase);
        for (auto& t : fields) t.clear();
        output.clear();
        nearOutput.clear();
        *this = {};
    }
    void reset() { period = 0; }
    bool hasPair() const { return period > 0; }
    bool makeLuma(GLuint src, VideoTexture& dst, int w, int h, int cols, int rows) {
        if (!ensurePrograms()) return false;
        const int lw = cols * std::max(1, (w / cols) / 2);
        const int lh = rows * std::max(1, (h / rows) / 2);
        glActiveTexture(GL_TEXTURE0);
        const bool created = dst.ensure(lw, lh, GL_R8, false);
        if (!videoTarget(dst.id, lw, lh, created)) return false;
        glUseProgram(lumaProg);
        glUniform2f(locLumaGrid, float(cols), float(rows));
        bind(0, src);
        glDrawArrays(GL_TRIANGLES, 0, 3);
        return !created || glGetError() == GL_NO_ERROR;
    }
    bool pair(const VideoTexture& aLuma, const VideoTexture& bLuma,
              int w, int h, int cols, int rows, int64_t now, int64_t delta) {
        start = now;
        period = delta;
        tick = -1;
        if (!ensurePrograms()) return false;
        glUseProgram(phase);
        glUniform2f(locPhaseSrcPx,1.f/w,1.f/h);
        glUniform2f(locPhaseGrid,float(cols),float(rows));
        glUseProgram(flow);
        glUniform2f(locFlowGrid,float(cols),float(rows));
        glUniform2f(locFlowScale,float(w)/float(aLuma.w),float(h)/float(aLuma.h));
        bool anyCreated = false;
        for (int i=0;i<2;++i) {
            auto& t = fields[i];
            const bool created = t.ensure(cols*((w/cols+15)/16),rows*((h/rows+15)/16));
            anyCreated |= created;
            if (!videoTarget(t.id,t.w,t.h,created)) return false;
            bind(0,i ? bLuma.id : aLuma.id); bind(1,i ? aLuma.id : bLuma.id);
            glDrawArrays(GL_TRIANGLES,0,3);
        }
        return !anyCreated || glGetError() == GL_NO_ERROR;
    }
    bool draw(int mode, int64_t now, VideoTexture& prev, uint64_t prevSeq, GLuint prevNear,
              bool mip, GLuint& color, GLuint& depth, DepthSize size, float aspect,
              VideoTexture*& activeTex, uint64_t& mipKey) {
        if (!period || now-start >= period) return true;
        const float t = float(now - start) / float(period);
        // Skip full-frame synthesis when phase is effectively on an original keyframe.
        if (t <= 0.03f && (!depth || prevNear != 0)) {
            color = prev.id;
            if (depth) depth = prevNear;
            activeTex = &prev;
            mipKey = prevSeq;
            return true;
        }
        if (t >= 0.97f) return true;
        const int64_t frame = mode == 1 ? now*60/1000000000 : now;
        if (frame != tick) {
            tick = frame;
            glUseProgram(phase);
            glUniform1f(locPhaseT,t);
            bind(2,fields[0].id); bind(3,fields[1].id);
            if (!render(output,prev.id,color,prev.w,prev.h,1,1,GL_RGBA8,mip)) return false;
            ++gen;
            if (depth) {
                DepthRegion r(aspect,size);
                if (!render(nearOutput,prevNear,depth,size.w,size.h,r.scaleX(),r.scaleY(),GL_RGBA8,false)) return false;
            }
        }
        color = output.id;
        if (depth) depth = nearOutput.id;
        activeTex = &output;
        mipKey = gen;
        return true;
    }
};

class VideoEffects {
    struct Frame {
        VideoTexture color, luma, nearMap;
        uint64_t seq = 0;
        int64_t timeNs = 0, arrivedNs = 0;
        void clear() { color.clear(); luma.clear(); nearMap.clear(); *this = {}; }
    } pending[DepthPairer::kMaxPending], current, previous;
    DepthPairer pairer;
    GLuint fbo = 0, readFbo = 0;
    VideoInterpolation interp;
    int slot = -1, width = 0, height = 0, layout = 0, inputMode = 0;
    int fi = 0;
    unsigned revision = 0;
    uint64_t epoch = 0, received = 0;
    int64_t upload = 0;
    bool failed = false;
    int64_t rateStart = 0;
    int count = 0;
    int rateStreak = 0;
    bool tooFast = false;
    float cropX = 0, cropY = 0, scaleX = 0, scaleY = 0;
    bool colorHasMips = false;
    VideoTexture* activeTex = nullptr;
    GLuint mippedInputTex = 0;
    uint64_t mippedInputSeq = 0;
    uint64_t mipKey = 0;

    bool copy(GLuint src, VideoTexture& dst, int w, int h, bool allocMip) {
        const bool created = dst.ensure(w,h,GL_RGBA8,allocMip);
        if (!videoTarget(dst.id,w,h,created)) return false;
        glBindFramebuffer(GL_READ_FRAMEBUFFER, readFbo);
        glFramebufferTexture2D(GL_READ_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D,src,0);
        if (created && glCheckFramebufferStatus(GL_READ_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) return false;
        glBlitFramebuffer(0,0,w,h,0,0,w,h,GL_COLOR_BUFFER_BIT,GL_NEAREST);
        glBindFramebuffer(GL_READ_FRAMEBUFFER,fbo);
        dst.mipSeq = 0;
        return !created || glGetError() == GL_NO_ERROR;
    }

    bool process(const SpatialWindow& w, uint64_t seq, const ScreenDepth& depth,
                 DepthSize dims, int64_t now, GLuint& color, GLuint& nearTex) {
        const bool pairing = dims.w != 0;
        const bool fresh = seq != received;
        const bool mip = inputMode == 2 && layout == STEREO_2D;
        const int cols = isSbsStereoMode(layout) ? 2 : 1;
        const int rows = isOuStereoMode(layout) ? 2 : 1;
        exactPaired = false;
        colorHasMips = (inputMode == 2);
        activeTex = nullptr;
        mipKey = seq;
        if (fresh) {
            received = seq;
            if (fi) {
                if (!rateStart) rateStart = w.sourceTimeNs;
                else {
                    ++count;
                    const int64_t elapsed = w.sourceTimeNs - rateStart;
                    if (elapsed >= 750000000LL || count >= 45) {
                        const bool fast = elapsed > 0 &&
                            1000000000LL * count > (tooFast ? 32 : 38) * elapsed;
                        if (fast != tooFast) {
                            if (++rateStreak >= (fast ? 1 : 2)) {
                                tooFast = fast;
                                rateStreak = 0;
                            }
                        } else {
                            rateStreak = 0;
                        }
                        rateStart = w.sourceTimeNs;
                        count = 0;
                    }
                }
            }
        }
        if (tooFast && !pairing) {
            status = VIDEO_FPS;
            current.seq = previous.seq = 0;
            interp.reset();
            return true;
        }
        const bool activeFi = fi && !tooFast;
        if (!pairing) {
            if (fresh || !current.seq) {
                if (activeFi && current.seq) std::swap(current, previous);
                else previous.seq = 0;
                if (!copy(color, current.color, width, height, mip)) return false;
                current.seq = seq;
                current.timeNs = w.sourceTimeNs;
                current.arrivedNs = now;
                interp.reset();
                if (activeFi) {
                    if (!interp.makeLuma(current.color.id, current.luma, width, height, cols, rows)) return false;
                    const int64_t delta = current.timeNs - previous.timeNs;
                    if (previous.seq && previous.timeNs && previous.luma.id &&
                        delta >= 20000000 && delta <= 100000000) {
                        if (!interp.pair(previous.luma, current.luma, width, height, cols, rows, now, delta))
                            return false;
                    }
                }
            }
            nearTex = 0;
            color = current.color.id;
            colorHasMips = mip;
            activeTex = &current.color;
            displayed = current.seq;
            mipKey = displayed;
            if (fi) {
                if (tooFast) status = VIDEO_FPS;
                else if (!activeFi || !interp.hasPair()) status = VIDEO_BUFFERING;
                else {
                    status = VIDEO_INTERPOLATING;
                    if (!interp.draw(fi, now, previous.color, previous.seq, 0, mip,
                                     color, nearTex, dims, w.aspect, activeTex, mipKey))
                        return false;
                    colorHasMips = mip;
                }
            }
            return true;
        }

        if (fresh) {
            const int dstIdx = pairer.recordFresh(seq, now);
            Frame& dst = pending[dstIdx];
            if (!copy(color, dst.color, width, height, mip)) return false;
            dst.seq = seq;
            dst.timeNs = w.sourceTimeNs;
            dst.arrivedNs = now;
        }
        const auto& t = depth.last;
        bool updated = depth.status == 2 && upload != t.uploadNs;
        if (updated) upload = t.uploadNs;
        if (updated && t.cut) {
            // A model result can correct the same sequence after interpolation.
            interp.reset();
            previous.seq = 0;
        }

        const DepthPairDecision d = pairer.step(seq, depth.status, t.seq, depth.holdNs, now);
        if (d.promoteIndex >= 0) {
            Frame& matched = pending[d.promoteIndex];
            if (activeFi && current.seq) std::swap(current, previous);
            else previous.seq = 0;
            std::swap(current, matched);
            matched.seq = 0;
            interp.reset();
            if (activeFi) {
                if (!interp.makeLuma(current.color.id, current.luma, width, height, cols, rows)) return false;
                const int64_t delta = current.timeNs - previous.timeNs;
                if (previous.seq && previous.timeNs && previous.luma.id &&
                    delta >= 20000000 && delta <= 100000000 && !t.cut) {
                    if (!interp.pair(previous.luma, current.luma, width, height, cols, rows, now, delta))
                        return false;
                }
            }
            updated = true;
        }
        if (updated && depth.status == 2 && current.seq == t.seq &&
            !copy(depth.texture, current.nearMap, dims.w, dims.h, false)) return false;

        if (d.resetInterp) {
            interp.reset();
            previous.seq = 0;
            if (d.action != DepthPairDecision::HOLD_CURRENT) current.seq = 0;
        }

        exactPaired = d.exactPaired;
        displayed = d.displayedSeq;
        mipKey = displayed;
        if (d.action == DepthPairDecision::HOLD_CURRENT) {
            color = current.color.id;
            colorHasMips = mip;
            activeTex = &current.color;
            nearTex = d.allowDepth ? current.nearMap.id : 0;
        } else if (d.action == DepthPairDecision::HOLD_PENDING && d.pendingIndex >= 0) {
            color = pending[d.pendingIndex].color.id;
            colorHasMips = mip;
            activeTex = &pending[d.pendingIndex].color;
            nearTex = d.allowDepth ? depth.texture : 0;
        } else {
            // Keep input color (latest easu.texture) untouched; it already has mipmaps when inputMode == 2.
            colorHasMips = (inputMode == 2);
            activeTex = nullptr;
            nearTex = d.allowDepth ? depth.texture : 0;
        }

        if (fi) {
            if (tooFast) status = VIDEO_FPS;
            else if (!activeFi || !interp.hasPair() || !exactPaired) status = VIDEO_BUFFERING;
            else {
                status = VIDEO_INTERPOLATING;
                if (!interp.draw(fi, now, previous.color, previous.seq, previous.nearMap.id, mip,
                                 color, nearTex, dims, w.aspect, activeTex, mipKey))
                    return false;
                colorHasMips = mip;
            }
        }
        return true;
    }
public:
    VideoStatus status = VIDEO_OFF;
    uint64_t displayed = 0;
    bool exactPaired = false;

    void clear() {
        interp.clear();
        for (auto& p : pending) p.clear();
        current.clear();
        previous.clear();
        glDeleteFramebuffers(1,&fbo);
        glDeleteFramebuffers(1,&readFbo);
        *this = VideoEffects{};
    }

    // Decide before preparing the GL input. A blocked request must leave the
    // user's ordinary upscale, mipmapping and denoise settings in effect.
    static VideoStatus check(int primary, const SpatialWindow& w, int depthMode,
                             int fi, float fps) {
        if (!fi) return VIDEO_OFF;
        const int sw = int(std::lround(w.texW*w.cropScaleX)), sh = int(std::lround(w.texH*w.cropScaleY));
        if ((primary != 0 && primary != 1) || sw <= 0 || sh <= 0) return VIDEO_WAIT;
        if (isSphereStereoMode(w.stereoMode)) return VIDEO_LAYOUT;
        if (primary == 1 && fps > 33) return VIDEO_FPS;
        const int64_t area = int64_t(sw)*sh;
        if (depthMode && w.stereoMode == STEREO_2D && area > 2560*1440) return VIDEO_DEPTH_SIZE;
        if (area > 4096*2304) return VIDEO_SIZE;
        if (w.sourceTimeNs <= 0) return VIDEO_NO_TIME;
        return VIDEO_BUFFERING;
    }

    void update(int primary, const SpatialWindow& w, uint64_t seq, const ScreenDepth& depth,
                int depthMode, int requestedFi, VideoStatus requested,
                GLuint vao, EasuSize size, int& mode, GLuint& color, GLuint& nearTex) {
        const bool pair = (primary == 0 || primary == 1) && depth.status > 0;
        if (pair && requested == VIDEO_BUFFERING && int64_t(size.w)*size.h > 2560*1440)
            requested = VIDEO_DEPTH_SIZE;
        status = requested;
        displayed = seq;
        exactPaired = false;
        int f = status == VIDEO_BUFFERING ? requestedFi : 0;
        if (slot != primary || epoch != depth.epoch() || revision != w.sourceRevision ||
            cropX != w.cropOffX || cropY != w.cropOffY || scaleX != w.cropScaleX || scaleY != w.cropScaleY ||
            width != size.w || height != size.h || layout != w.stereoMode || inputMode != mode ||
            fi != f || (!pair && !f)) {
            if (fbo) clear();
            status = requested;
            displayed = seq;
            exactPaired = false;
        }
        if (!pair && !f) return;
        if (!fbo) {
            glGenFramebuffers(1,&fbo);
            glGenFramebuffers(1,&readFbo);
            cropX = w.cropOffX; cropY = w.cropOffY; scaleX = w.cropScaleX; scaleY = w.cropScaleY;
            slot = primary; epoch = depth.epoch(); revision = w.sourceRevision;
            width = size.w; height = size.h; layout = w.stereoMode; inputMode = mode;
            fi = f;
            pairer.reset(DepthPairer::capacityForPixels(width, height));
        }
        glBindFramebuffer(GL_FRAMEBUFFER,fbo);
        glBindVertexArray(vao);
        glDisable(GL_BLEND);
        glDisable(GL_DEPTH_TEST);
        glActiveTexture(GL_TEXTURE0);
        GLuint input = color;
        colorHasMips = false;
        activeTex = nullptr;
        if (!failed && mode != 0) {
            bool ok = process(w,seq,depth,depthSize(pair ? depthMode : 0),
                              ExternalPoseState::monotonicNowNs(), color, nearTex);
            if (!ok) failed = true;
        }
        glBindFramebuffer(GL_FRAMEBUFFER,0);
        glActiveTexture(GL_TEXTURE0);
        if (failed || !mode) {
            status = VIDEO_GL_ERROR;
            nearTex = 0;
            exactPaired = false;
            color = input;
            if (mode == 2 && layout == STEREO_2D && input &&
                (input != mippedInputTex || seq != mippedInputSeq)) {
                glBindTexture(GL_TEXTURE_2D, input);
                glGenerateMipmap(GL_TEXTURE_2D);
                mippedInputTex = input;
                mippedInputSeq = seq;
            }
        } else if (colorHasMips && mode == 2 && layout == STEREO_2D && color) {
            if (activeTex) {
                if (activeTex->mipSeq != mipKey) {
                    glBindTexture(GL_TEXTURE_2D, activeTex->id);
                    glGenerateMipmap(GL_TEXTURE_2D);
                    activeTex->mipSeq = mipKey;
                }
            } else if (color != mippedInputTex || mipKey != mippedInputSeq) {
                glBindTexture(GL_TEXTURE_2D, color);
                glGenerateMipmap(GL_TEXTURE_2D);
                mippedInputTex = color;
                mippedInputSeq = mipKey;
            }
        } else if (mode == 2 && !colorHasMips) {
            mode = 3;
        }
        glActiveTexture(GL_TEXTURE0);
    }
};
} // namespace ph
