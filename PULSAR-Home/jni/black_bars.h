#pragma once
#include <algorithm>
#include <array>
#include <cstdint>
#include <cmath>

namespace ph {
// All margins are per-eye source pixels, ordered left, top, right, bottom.
struct BlackBars {
    static constexpr int W=320, H=180;
    using Edges = std::array<int,4>;
    struct Sample {
        Edges bars{}, detail{W,H,W,H}, picture{W,H,W,H};
    };
    static Sample eye(const uint8_t* pixels, int pitch) {
        Sample s;
        auto level = [&](int x,int y) {
            const uint8_t* c = pixels + 4*(y*pitch+x);
            return std::max({c[0],c[1],c[2]});
        };
        for(int side=0;side<4;side++) {
            bool horizontal = side%2==1;
            int depth=horizontal?H:W, span=horizontal?W:H;
            for(int line=0;line<=depth*35/100;line++) {
                int pos=side<2?line:depth-1-line;
                auto at=[&](int j){return horizontal?level(j,pos):level(pos,j);};
                int lit=0;
                bool bright=false;
                for(int j=0;j<48;j++) {
                    auto v=at((2*j+1)*span/96);
                    lit+=v>9;
                    bright|=v>36;
                }
                // A narrow subtitle stroke can land between the 48 regular samples.
                if(lit<2 && !bright) {
                    for(int j=1;j<span;j+=2) if(at(j)>36) {bright=true; break;}
                }
                if(bright || lit>=2) s.detail[side]=std::min(line,s.detail[side]);
                if(lit>=2) {
                    if(line>=2 && s.detail[side]>=line-1) s.bars[side]=line;
                    if(lit>=12) s.picture[side]=line;
                    break;
                }
            }
        }
        int center=0;
        for(int y=0;y<6;y++)for(int x=0;x<10;x++)
            center+=level((2*x+1)*W/20,(2*y+1)*H/12)>20;
        for(int i=0;i<2;i++) {
            if(center<5 || !s.bars[i] || !s.bars[i+2] || std::abs(s.bars[i]-s.bars[i+2])>1)
                s.bars[i]=s.bars[i+2]=0;
        }
        return s;
    }
    static Sample measure(const uint8_t* pixels, int cols,int rows) {
        Sample a=eye(pixels,W*cols);
        if(cols*rows==1) return a;
        Sample b=eye(pixels+4*W*(cols==2?1:H),W*cols);
        for(int i=0;i<4;i++) {
            a.bars[i]=std::min(a.bars[i],b.bars[i]);
            a.detail[i]=std::min(a.detail[i],b.detail[i]);
            a.picture[i]=std::min(a.picture[i],b.picture[i]);
        }
        return a;
    }

    Edges trim{}, previous{}, earliest{W,H,W,H};
    int hits[2]{}, changes[2]{};
    bool protect[4]{};
    void update(const Sample& s) {
        for(int axis=0;axis<2;axis++) {
            int other=axis+2;
            bool expanded=s.picture[axis]<trim[axis] && s.picture[other]<trim[other];
            bool occupied=trim[axis] || trim[other];
            for(int i:{axis,other}) {
                if(!trim[i]) {
                    if(s.detail[i]>0) earliest[i]=std::min(earliest[i],s.detail[i]);
                } else if(expanded || s.picture[i]==0) {
                    trim[axis]=trim[other]=0;
                    earliest[axis]=earliest[other]=axis?H:W;
                    changes[axis]++;
                    break;
                } else if(s.detail[i]<trim[i]) {
                    protect[i]=trim[i]-s.detail[i]>1;
                    trim[i]=protect[i]?0:s.detail[i];
                }
            }
            if(occupied || changes[axis]>=2 || !s.bars[axis] || !s.bars[other]) {
                hits[axis]=0;
                continue;
            }
            bool same=previous[axis]==s.bars[axis] && previous[other]==s.bars[other];
            hits[axis]=same?hits[axis]+1:1;
            if(hits[axis]>=3)for(int i:{axis,other}) {
                if(s.bars[i]>earliest[i]+1) protect[i]=true;
                if(!protect[i]) trim[i]=std::min(earliest[i],s.bars[i]);
            }
        }
        previous=s.bars;
    }
};
}
