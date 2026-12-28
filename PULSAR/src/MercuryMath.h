#pragma once
#include <onnxruntime_cxx_api.h>
#include <algorithm>
#include <array>
#include <cmath>
#include <stdexcept>

using Frame = std::array<unsigned char, 640*480>;
using Tile = std::array<float, 128*128>;
struct Ray { double x, y, z; };
struct Camera {
    double fx, fy, cx, cy, a, b, unused2, c, d, p, q, unused7, r[9], position;
};
static_assert(sizeof(Camera) == 22*sizeof(double));

static double dot(Ray a, Ray b) { return a.x*b.x + a.y*b.y + a.z*b.z; }
static Ray unit(Ray a) {
    double length = std::sqrt(dot(a,a));
    return {a.x/length, a.y/length, a.z/length};
}

struct Crop {
    Ray look;
    double radius;
    int hand;
    double cosine=1, sine=0;

    void orient(double angle) {
        cosine=std::cos(angle);
        sine=std::sin(angle);
    }

    Crop(const float *box, int h, int shift) : hand(h) {
        double x = (320.f + box[2+h]*320.f) - double(320+shift);
        double y = (240.f + box[4+h]*320.f) - 240.;
        double half = box[6+h]*640.f;
        if (!(half > 0)) throw std::runtime_error("invalid box");
        look = unit({x,y,416});
        double angle = 0;
        for (double u : {-half,half}) for (double v : {-half,half}) {
            double corner = std::acos(dot(unit({x+u,y+v,416}), look));
            if (!std::isfinite(corner)) throw std::runtime_error("invalid corner");
            angle = std::max(angle, corner);
        }
        radius = .65*std::tan(angle/2);
    }

    // Inverse of unit(ray()) for a unit direction. In this virtual stereo
    // frame +Z is forward and +Y points down, like the model input tile.
    std::array<double,2> project(Ray dir) const {
        double z=dot(look,dir);
        double k=(dir.z+z)/(1+look.z);
        double scale=(1+z)*radius;
        double u=(dir.x-k*look.x)/scale, v=(dir.y-k*look.y)/scale;
        if (!std::isfinite(u) || !std::isfinite(v)) throw std::runtime_error("invalid history projection");
        double x=cosine*u+sine*v, y=cosine*v-sine*u;
        return {hand?-x:x,y};
    }

    Ray ray(double u, double v) const {
        double x = (hand ? -u : u)*radius, y = v*radius;
        double a=cosine*x-sine*y, b=sine*x+cosine*y;
        double z = 1-a*a-b*b;
        double t = 2*(a*look.x+b*look.y);
        double k = z - t/(1+look.z);
        return {2*a+k*look.x, 2*b+k*look.y, z*look.z-t};
    }
};

struct Pixel { double u, v; };
struct BehindCamera : std::runtime_error {
    BehindCamera() : std::runtime_error("behind camera") {}
};
static double sensorDepth(const Camera &cam, Ray ray) {
    return ray.x*cam.r[2]+ray.y*cam.r[5]+ray.z*cam.r[8];
}
static Pixel sensor(const Camera &cam, Ray ray) {
    auto component = [&](int j) {
        return ray.x*cam.r[j] + ray.y*cam.r[j+3] + ray.z*cam.r[j+6];
    };
    double z = sensorDepth(cam,ray);
    if (!std::isfinite(z)) throw std::runtime_error("nonfinite projection depth");
    if (z <= 0) throw BehindCamera();
    double x = component(0)/z, y = component(1)/z;
    double r = std::hypot(x,y), theta = std::atan(r), s = theta*theta;
    double scale = r == 0 ? 1 : theta*(1+s*(cam.a+s*(cam.b+s*(cam.c+s*cam.d))))/r;
    double u = cam.cx + cam.fx*x*scale + cam.fx*(2*cam.p*x*y + cam.q*(r*r+2*x*x));
    double v = cam.cy + cam.fy*y*scale + cam.fy*(2*cam.q*x*y + cam.p*(r*r+2*y*y));
    if (!std::isfinite(u) || !std::isfinite(v)) throw std::runtime_error("nonfinite map");
    return {u,v};
}

static int interpolate(const Frame &image, Pixel uv) {
    auto [u,v] = uv;
    // INTER_LINEAR and BORDER_CONSTANT(0), matching joint_crop.
    // Near the projection horizon a finite point can overflow fixed-point
    // conversion. Both interpolation neighbours are already outside here.
    if (u<=-1 || u>=640 || v<=-1 || v>=480) return 0;
    int ix = std::lrintf(float(u)*32), iy = std::lrintf(float(v)*32);
    int a = ix & 31, b = iy & 31, col = (ix-a)/32, row = (iy-b)/32;
    auto pixel = [&](int i, int j) {
        return i >= 0 && i < 640 && j >= 0 && j < 480 ? image[j*640+i] : 0;
    };
    int top = (32-a)*pixel(col,row) + a*pixel(col+1,row);
    int bottom = (32-a)*pixel(col,row+1) + a*pixel(col+1,row+1);
    return ((32-b)*top + b*bottom + 512) >> 10;
}

static int sample(const Frame &image, const Camera &cam, Ray ray, int &outside, int *clipped) {
    // Only image padding may use the same zero border as interpolate().
    // Calibration, crop centres and actual joint rays still require positive Z.
    if (clipped) {
        double z=sensorDepth(cam,ray);
        if (!std::isfinite(z)) throw std::runtime_error("nonfinite projection depth");
        if (z<=0) {
            ++*clipped;
            ++outside;
            return 0;
        }
    }
    Pixel uv = sensor(cam,ray);
    outside += uv.u < 0 || uv.u >= 639 || uv.v < 0 || uv.v >= 479;
    return interpolate(image,uv);
}

template<size_t N> static void normalize(std::array<float,N> &tile) {
    double sum = 0, squares = 0;
    for (float value : tile) {
        sum += value;
        squares += double(value)*value;
    }
    double mean = sum/tile.size(), var = squares/tile.size()-mean*mean;
    if (!(var > 0)) throw std::runtime_error("invalid variance");
    float gain = float(.25/std::sqrt(var));
    double scaled = 0;
    for (float &v : tile) { v *= gain; scaled += v; }
    float shift = float(.5-scaled/tile.size());
    for (float &v : tile) v += shift;
}

static int extract(const Frame &frame, const Camera &camera, const Crop &crop, Tile &tile, int *clipped=nullptr) {
    if (clipped) sensor(camera,crop.look);
    int outside = 0;
    for (int y = 0; y < 128; y++) for (int x = 0; x < 128; x++)
        tile[y*128+x] = sample(frame,camera,crop.ray(x/64.-1,y/64.-1),outside,clipped)/255.f;
    normalize(tile);
    return outside;
}

static Ray decode(const float *heat, const Crop &crop) {
    int peak = std::max_element(heat,heat+484)-heat;
    int x = peak%22, y = peak/22;
    int dx = std::min(x,21-x), dy = std::min(y,21-y);
    double mass = 0, sx = 0, sy = 0;
    for (int j = y-dy; j <= y+dy; j++) for (int i = x-dx; i <= x+dx; i++) {
        double w = heat[j*22+i];
        mass += w;
        sx += i*w;
        sy += j*w;
    }
    if (mass == 0) throw std::runtime_error("zero heatmap mass");
    return unit(crop.ray((sx/mass+.5)/11-1, (sy/mass+.5)/11-1));
}

static const float *values(const Ort::Value &tensor, size_t length) {
    auto info = tensor.GetTensorTypeAndShapeInfo();
    if (info.GetElementType() != ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT ||
        info.GetElementCount() != length) throw std::runtime_error("unexpected tensor");
    const float *p = tensor.GetTensorData<float>();
    for (size_t i = 0; i < length; i++)
        if (!std::isfinite(p[i])) throw std::runtime_error("nonfinite output");
    return p;
}
