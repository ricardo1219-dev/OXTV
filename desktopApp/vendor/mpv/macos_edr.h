#pragma once

#import <AppKit/AppKit.h>
#import <QuartzCore/CAMetalLayer.h>
#import <QuartzCore/CAEDRMetadata.h>
#include <atomic>
#include <mutex>

@interface OxtvHdrView : NSView
@end
@implementation OxtvHdrView
- (NSView *)hitTest:(NSPoint)point { return nil; }
@end

namespace mediampv {

// The AppKit view lives on the AppKit thread. GL and the shared IOSurface are owned
// by the existing MediaMP render thread.
class MacosEdrOutput final {
public:
    ~MacosEdrOutput() {
        auto *view = view_;
        if (view) dispatch_async(dispatch_get_main_queue(), ^{ [view removeFromSuperview]; });
    }

    bool active() {
        std::lock_guard<std::mutex> lock(layerMutex_);
        return layer_ != nil && !failed_;
    }

    void reportFailure() { failed_ = true; }

    bool setViewport(id windowHandle, CGRect pixels, float minNits, float maxNits) {
        __block bool enabled = false;
        auto update = ^{
            NSWindow *window = nil;
            if ([windowHandle isKindOfClass:NSWindow.class]) window = windowHandle;
            else if ([windowHandle isKindOfClass:NSView.class]) window = [windowHandle window];
            auto *parent = window.contentView;
            if (@available(macOS 12.3, *)) {
                if (!failed_ && parent && window.screen.maximumPotentialExtendedDynamicRangeColorComponentValue > 1.0 &&
                    pixels.size.width > 0 && pixels.size.height > 0) {
                    if (!view_) {
                        auto device = MTLCreateSystemDefaultDevice();
                        if (!device) return;
                        auto layer = [CAMetalLayer layer];
                        layer.device = device;
                        layer.pixelFormat = MTLPixelFormatRGBA16Float;
                        layer.framebufferOnly = NO;
                        layer.opaque = YES;
                        layer.allowsNextDrawableTimeout = YES;
                        auto space = CGColorSpaceCreateWithName(kCGColorSpaceITUR_2100_PQ);
                        layer.colorspace = space;
                        CGColorSpaceRelease(space);
                        layer.wantsExtendedDynamicRangeContent = YES;
                        view_ = [[OxtvHdrView alloc] initWithFrame:NSZeroRect];
                        view_.wantsLayer = YES;
                        view_.layer = layer;
                    }
                    auto *layer = (CAMetalLayer *)view_.layer;
                    if (minNits_ != minNits || maxNits_ != maxNits || !layer.EDRMetadata) {
                        layer.EDRMetadata = [CAEDRMetadata HDR10MetadataWithMinLuminance:minNits
                            maxLuminance:maxNits opticalOutputScale:10000.0f];
                        minNits_ = minNits;
                        maxNits_ = maxNits;
                    }
                    const auto scale = window.backingScaleFactor;
                    auto frame = CGRectMake(pixels.origin.x / scale, pixels.origin.y / scale,
                        pixels.size.width / scale, pixels.size.height / scale);
                    if (!parent.isFlipped) frame.origin.y = NSHeight(parent.bounds) - NSMaxY(frame);
                    if (!NSEqualRects(view_.frame, frame)) view_.frame = frame;
                    if (layer.contentsScale != scale) layer.contentsScale = scale;
                    if (!CGSizeEqualToSize(layer.drawableSize, pixels.size)) layer.drawableSize = pixels.size;
                    if (view_.superview != parent) {
                        [view_ removeFromSuperview];
                        [parent addSubview:view_ positioned:NSWindowAbove relativeTo:nil];
                    }
                    {
                        std::lock_guard<std::mutex> lock(layerMutex_);
                        layer_ = layer;
                    }
                    enabled = true;
                    return;
                }
            }
            {
                std::lock_guard<std::mutex> lock(layerMutex_);
                layer_ = nil;
            }
            [view_ removeFromSuperview];
            view_ = nil;
        };
        if (NSThread.isMainThread) update();
        else dispatch_sync(dispatch_get_main_queue(), update);
        return enabled;
    }

    void releaseGl() {
        if (fbo_) glDeleteFramebuffers(1, &fbo_);
        if (glTexture_) glDeleteTextures(1, &glTexture_);
        if (surface_) CFRelease(surface_);
        fbo_ = glTexture_ = 0;
        surface_ = nullptr;
        metalTexture_ = nil;
    }

    bool render(CGLContextObj context, mpv_render_context *mpv) {
        @autoreleasepool {
            CAMetalLayer *layer;
            {
                std::lock_guard<std::mutex> lock(layerMutex_);
                layer = layer_;
            }
            if (!layer) return false;
            auto drawable = [layer nextDrawable];
            if (!drawable) return true;
            auto texture = drawable.texture;
            if (!ensureBuffer(context, texture.device, (int)texture.width, (int)texture.height)) return false;
            int renderNow = 0;
            mpv_opengl_fbo target{(int)fbo_, width_, height_, GL_RGBA16F};
            mpv_render_param params[] = {
                {MPV_RENDER_PARAM_OPENGL_FBO, &target},
                {MPV_RENDER_PARAM_BLOCK_FOR_TARGET_TIME, &renderNow},
                {MPV_RENDER_PARAM_INVALID, nullptr},
            };
            if (mpv_render_context_render(mpv, params) < 0) return false;
            glBindFramebuffer(GL_FRAMEBUFFER, fbo_);
            glColorMask(GL_FALSE, GL_FALSE, GL_FALSE, GL_TRUE);
            glClearColor(0.f, 0.f, 0.f, 1.f);
            glClear(GL_COLOR_BUFFER_BIT);
            glColorMask(GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            glFinish();
            auto command = [queue_ commandBuffer];
            auto blit = [command blitCommandEncoder];
            if (!command || !blit) return false;
            [blit copyFromTexture:metalTexture_ sourceSlice:0 sourceLevel:0 sourceOrigin:MTLOriginMake(0, 0, 0)
                       sourceSize:MTLSizeMake(width_, height_, 1) toTexture:texture destinationSlice:0
                  destinationLevel:0 destinationOrigin:MTLOriginMake(0, 0, 0)];
            [blit endEncoding];
            [command presentDrawable:drawable];
            [command commit];
            [command waitUntilCompleted];
            return command.status == MTLCommandBufferStatusCompleted;
        }
    }

private:
    bool ensureBuffer(CGLContextObj context, id<MTLDevice> device, int width, int height) {
        if (fbo_ && width_ == width && height_ == height && metalTexture_.device == device) return true;
        releaseGl();
        surface_ = IOSurfaceCreate((__bridge CFDictionaryRef) @{
            (id)kIOSurfaceWidth: @(width),
            (id)kIOSurfaceHeight: @(height),
            (id)kIOSurfaceBytesPerElement: @8,
            (id)kIOSurfacePixelFormat: @((uint32_t)'RGhA'),
        });
        if (!surface_) return false;
        glGenTextures(1, &glTexture_);
        glBindTexture(GL_TEXTURE_RECTANGLE, glTexture_);
        auto result = CGLTexImageIOSurface2D(context, GL_TEXTURE_RECTANGLE, GL_RGBA16F, width, height,
            GL_RGBA, GL_HALF_FLOAT, surface_, 0);
        glBindTexture(GL_TEXTURE_RECTANGLE, 0);
        if (result != kCGLNoError) {
            releaseGl();
            return false;
        }
        glGenFramebuffers(1, &fbo_);
        glBindFramebuffer(GL_FRAMEBUFFER, fbo_);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_RECTANGLE, glTexture_, 0);
        bool complete = glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE;
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        auto descriptor = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatRGBA16Float
            width:width height:height mipmapped:NO];
        descriptor.storageMode = MTLStorageModeShared;
        metalTexture_ = [device newTextureWithDescriptor:descriptor iosurface:surface_ plane:0];
        queue_ = [device newCommandQueue];
        if (!complete || !metalTexture_ || !queue_) {
            releaseGl();
            return false;
        }
        width_ = width;
        height_ = height;
        return true;
    }

    std::mutex layerMutex_;
    std::atomic_bool failed_ = false;
    CAMetalLayer *layer_ = nil;
    OxtvHdrView *view_ = nil;
    float minNits_ = 0.f, maxNits_ = 0.f;
    IOSurfaceRef surface_ = nullptr;
    id<MTLTexture> metalTexture_ = nil;
    id<MTLCommandQueue> queue_ = nil;
    GLuint fbo_ = 0, glTexture_ = 0;
    int width_ = 0, height_ = 0;
};
}
