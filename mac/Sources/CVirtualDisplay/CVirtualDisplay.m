#import "CVirtualDisplay.h"

// Declarations of the undocumented classes. They are looked up at run time, never
// linked, so a macOS version without them produces an error instead of a launch crash.
@protocol QMPrivMode
- (id)initWithWidth:(uint32_t)w height:(uint32_t)h refreshRate:(double)r;
@end
@protocol QMPrivSettings
@property(nonatomic, strong) NSArray *modes;
@property(nonatomic) uint32_t hiDPI;
@end
@protocol QMPrivDescriptor
@property(nonatomic, strong) dispatch_queue_t queue;
@property(nonatomic, strong) NSString *name;
@property(nonatomic) uint32_t maxPixelsWide;
@property(nonatomic) uint32_t maxPixelsHigh;
@property(nonatomic) CGSize sizeInMillimeters;
@property(nonatomic) uint32_t vendorID;
@property(nonatomic) uint32_t productID;
@property(nonatomic) uint32_t serialNum;
@property(nonatomic) CGPoint redPrimary;
@property(nonatomic) CGPoint greenPrimary;
@property(nonatomic) CGPoint bluePrimary;
@property(nonatomic) CGPoint whitePoint;
@end
@protocol QMPrivDisplay
- (id)initWithDescriptor:(id)descriptor;
- (BOOL)applySettings:(id)settings;
@property(nonatomic, readonly) CGDirectDisplayID displayID;
@end

@implementation QMVirtualDisplay {
    id<QMPrivDisplay> _display;
}

+ (NSString *)missingAPI {
    NSDictionary<NSString *, NSArray<NSString *> *> *needed = @{
        @"CGVirtualDisplay" : @[ @"initWithDescriptor:", @"applySettings:", @"displayID" ],
        @"CGVirtualDisplayDescriptor" : @[
            @"setQueue:", @"setName:", @"setMaxPixelsWide:", @"setMaxPixelsHigh:",
            @"setSizeInMillimeters:", @"setVendorID:", @"setProductID:", @"setSerialNum:"
        ],
        @"CGVirtualDisplayMode" : @[ @"initWithWidth:height:refreshRate:" ],
        @"CGVirtualDisplaySettings" : @[ @"setModes:", @"setHiDPI:" ],
    };
    for (NSString *name in needed) {
        Class cls = NSClassFromString(name);
        if (!cls) return name;
        for (NSString *sel in needed[name]) {
            if (![cls instancesRespondToSelector:NSSelectorFromString(sel)])
                return [NSString stringWithFormat:@"-[%@ %@]", name, sel];
        }
    }
    return nil;
}

static NSError *QMError(NSString *text) {
    return [NSError errorWithDomain:@"QMVirtualDisplay" code:1
                           userInfo:@{NSLocalizedDescriptionKey : text}];
}

- (instancetype)initWithName:(NSString *)name serial:(uint32_t)serial
                    maxWidth:(uint32_t)maxWidth maxHeight:(uint32_t)maxHeight
                millimetersW:(double)mmW millimetersH:(double)mmH error:(NSError **)error {
    if (!(self = [super init])) return nil;
    NSString *missing = [QMVirtualDisplay missingAPI];
    if (missing) {
        if (error) *error = QMError([@"This macOS version no longer has " stringByAppendingString:missing]);
        return nil;
    }
    id<QMPrivDescriptor> d = [[NSClassFromString(@"CGVirtualDisplayDescriptor") alloc] init];
    d.queue = dispatch_queue_create("questmac.virtualdisplay", DISPATCH_QUEUE_SERIAL);
    d.name = name;
    d.maxPixelsWide = maxWidth;
    d.maxPixelsHigh = maxHeight;
    d.sizeInMillimeters = CGSizeMake(mmW, mmH);
    d.vendorID = 0x514D;  // "QM"
    d.productID = 0x0001;
    d.serialNum = serial;
    if ([(id)d respondsToSelector:@selector(setRedPrimary:)] &&
        [(id)d respondsToSelector:@selector(setGreenPrimary:)] &&
        [(id)d respondsToSelector:@selector(setBluePrimary:)] &&
        [(id)d respondsToSelector:@selector(setWhitePoint:)]) {  // sRGB
        d.redPrimary = CGPointMake(0.640, 0.330);
        d.greenPrimary = CGPointMake(0.300, 0.600);
        d.bluePrimary = CGPointMake(0.150, 0.060);
        d.whitePoint = CGPointMake(0.3127, 0.3290);
    }
    _display = [(id<QMPrivDisplay>)[NSClassFromString(@"CGVirtualDisplay") alloc] initWithDescriptor:d];
    if (!_display || _display.displayID == kCGNullDirectDisplay) {
        if (error) *error = QMError(@"macOS refused to create another virtual display");
        return nil;
    }
    return self;
}

- (BOOL)applyWidth:(uint32_t)width height:(uint32_t)height refresh:(double)refresh hiDPI:(BOOL)hiDPI {
    id mode = [(id<QMPrivMode>)[NSClassFromString(@"CGVirtualDisplayMode") alloc]
        initWithWidth:width height:height refreshRate:refresh];
    if (!mode) return NO;
    id<QMPrivSettings> s = [[NSClassFromString(@"CGVirtualDisplaySettings") alloc] init];
    s.hiDPI = hiDPI ? 1 : 0;
    s.modes = @[ mode ];
    return [_display applySettings:s];
}

- (CGDirectDisplayID)displayID { return _display.displayID; }

@end
