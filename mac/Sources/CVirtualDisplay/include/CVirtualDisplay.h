#import <CoreGraphics/CoreGraphics.h>
#import <Foundation/Foundation.h>

NS_ASSUME_NONNULL_BEGIN

/// Public face of Apple's private CGVirtualDisplay API. If a macOS update breaks
/// it, this file and its .m are the only places to fix.
@interface QMVirtualDisplay : NSObject

/// Nil when every private class and selector we need exists, otherwise what is missing.
+ (nullable NSString *)missingAPI;

/// Maximum size is fixed for the display's whole life; later modes must fit in it.
- (nullable instancetype)initWithName:(NSString *)name
                               serial:(uint32_t)serial
                             maxWidth:(uint32_t)maxWidth
                            maxHeight:(uint32_t)maxHeight
                         millimetersW:(double)mmW
                         millimetersH:(double)mmH
                                error:(NSError **)error;

/// Offers exactly one pixel size (plus its Retina variant when hiDPI is set).
- (BOOL)applyWidth:(uint32_t)width
            height:(uint32_t)height
           refresh:(double)refresh
             hiDPI:(BOOL)hiDPI;

@property(nonatomic, readonly) CGDirectDisplayID displayID;

@end

NS_ASSUME_NONNULL_END
