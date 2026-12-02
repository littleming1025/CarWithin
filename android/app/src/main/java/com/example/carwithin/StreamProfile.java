package com.example.carwithin;

/** Full description of one instrument output preset. */
public record StreamProfile(int width, int height, int fps, int bitrate, int rotation, Scale scale,
                            Codec codec, int jpegQuality, Transport transport,
                            int avcProfile, boolean prioritizeQuality) {
    /** Temporary product gate. Set true to restore Ninebot 4.3 UI, preset and saved profiles. Protocol sources stay intact. */
    public static final boolean NINEBOT_JPEG43_ENABLED = true;
    public boolean isAvailable(){return NINEBOT_JPEG43_ENABLED || codec!=Codec.JPEG || transport==Transport.TAILING_TCP;}
    public enum Codec { H264, JPEG }
    public enum Scale { FIT, CROP, STRETCH }
    /** DIRECT sends the private RTP straight to UDP 5012 (five-inch / 4.3-inch). KCP wraps it in
     *  the ikcp conv=3 reliable layer the seven-inch meter requires on the same port. */
    public enum Transport { DIRECT, KCP, TAILING_TCP, ZEEHO_TCP, ZEEHO_AE4I }
    public StreamProfile(int width,int height,int fps,int bitrate,int rotation,Scale scale) {
        this(width,height,fps,bitrate,rotation,scale,Codec.H264,80,Transport.DIRECT,
                com.example.carwithin.vendor.media.AvcProfile.BASELINE,false);
    }
    public StreamProfile(int width,int height,int fps,int bitrate,int rotation,Scale scale,Codec codec,int jpegQuality) {
        this(width,height,fps,bitrate,rotation,scale,codec,jpegQuality,Transport.DIRECT,
                com.example.carwithin.vendor.media.AvcProfile.BASELINE,false);
    }
    public StreamProfile(int width,int height,int fps,int bitrate,int rotation,Scale scale,
                         Codec codec,int jpegQuality,Transport transport) {
        this(width,height,fps,bitrate,rotation,scale,codec,jpegQuality,transport,
                com.example.carwithin.vendor.media.AvcProfile.BASELINE,false);
    }
    public static StreamProfile defaults() {
        return h264(848,480);
    }
    /** Seven-inch iOS capture: 1024×600 Baseline L3.1 carried over KCP (conv=3). Nominal 25 FPS from
     *  the decoder; bitrate still unverified so it keeps the shared 2 Mbps default. */
    public static StreamProfile sevenInch() {
        return new StreamProfile(1024,600,25,2000000,0,Scale.FIT,Codec.H264,80,Transport.KCP);
    }
    private static StreamProfile h264(int width, int height) {
        return new StreamProfile(width,height,20,2000000,0,Scale.FIT);
    }
    public static StreamProfile jpeg43(){return new StreamProfile(480,272,10,1500000,0,Scale.FIT,Codec.JPEG,80);}
    public static StreamProfile tailing43(){return new StreamProfile(480,272,20,1500000,0,Scale.FIT,Codec.JPEG,80,Transport.TAILING_TCP);}
    public static StreamProfile zeeho62(){return new StreamProfile(1024,480,25,2500000,0,Scale.FIT,Codec.H264,80,Transport.ZEEHO_TCP);}
    /** 2026 极核 AE4i Pro+ / AE4i Pro 6.2 寸：媒体通道上报 2048×968（1024×484 的 2 倍）。 */
    public static StreamProfile zeehoAE4i(){return new StreamProfile(2048,968,30,12000000,0,Scale.FIT,Codec.H264,80,Transport.ZEEHO_AE4I);}
    /** 按上游 AE4i 适配的规则计算自动码率，手动档由用户给定。 */
    public static int automaticBitrate(int fps) {
        int scaled = 2_500_000 * fps / 25 * 6;
        return Math.min(24_000_000, scaled);
    }
    public StreamProfile withVideo(int newFps,int newBitrate,int newAvcProfile,boolean quality) {
        return new StreamProfile(width,height,newFps,newBitrate,rotation,scale,codec,jpegQuality,transport,newAvcProfile,quality);
    }
    /** AE4i low-load output: halve both dimensions while keeping the same aspect ratio. */
    public StreamProfile withDimensions(int newWidth,int newHeight) {
        return new StreamProfile(newWidth,newHeight,fps,bitrate,rotation,scale,codec,jpegQuality,transport,avcProfile,prioritizeQuality);
    }
    public boolean zeeho(){
        return transport==Transport.ZEEHO_TCP || transport==Transport.ZEEHO_AE4I;
    }
    public String label(){
        if(transport==Transport.ZEEHO_AE4I)return "极核 AE4i Pro+ H.264 / TCP";
        if(transport==Transport.ZEEHO_TCP)return "极核 6.2 寸 H.264 / TCP";
        if(transport==Transport.TAILING_TCP)return "台铃 4.3 寸 JPEG / TCP";
        if(codec==Codec.JPEG)return "九号 4.3 寸 JPEG（测试）";
        if(transport==Transport.KCP)return "九号 7 寸 H.264 / KCP（实验）";
        return "九号 H.264";
    }
    public String encode(){return width+","+height+","+fps+","+bitrate+","+rotation+","+scale.ordinal()+","+codec.ordinal()+","+jpegQuality+","+transport.ordinal()+","+avcProfile+","+(prioritizeQuality?1:0);}
    public static StreamProfile decode(String text) {
        String[] v=text.split(",");
        if(v.length!=6 && v.length!=8 && v.length!=9 && v.length!=11)throw new IllegalArgumentException("配置字段不完整");
        return new StreamProfile(Integer.parseInt(v[0]),Integer.parseInt(v[1]),Integer.parseInt(v[2]),Integer.parseInt(v[3]),Integer.parseInt(v[4]),
                Scale.values()[Integer.parseInt(v[5])],
                v.length>=8?Codec.values()[Integer.parseInt(v[6])]:Codec.H264,
                v.length>=8?Integer.parseInt(v[7]):80,
                v.length>=9?Transport.values()[Integer.parseInt(v[8])]:Transport.DIRECT,
                v.length>=11?Integer.parseInt(v[9]):com.example.carwithin.vendor.media.AvcProfile.BASELINE,
                v.length>=11&&!"0".equals(v[10]));
    }
    public boolean requiresLevel4() {
        return avcLevel()>=40;
    }
    /** H.264 level based on macroblocks per second. 2048×968@45 needs level 4.2. */
    public int avcLevel() {
        int mb=((width+15)/16)*((height+15)/16);
        long mbs=(long)mb*fps;
        if(mb<=1620 && mbs<=40500 && width<=2048 && height<=1024)return 30;
        if(mb<=3600 && mbs<=108000 && width<=2048 && height<=1024)return 31;
        if(mb<=8192 && mbs<=245760)return 40;
        if(mb<=8704 && mbs<=522240)return 42;
        return 50;
    }
    public StreamProfile {
        if(transport==Transport.ZEEHO_TCP && (codec!=Codec.H264 || width!=1024 || height!=480))
            throw new IllegalArgumentException("极核 TCP 模式需要 1024×480 H.264");
        if(transport==Transport.ZEEHO_AE4I && (codec!=Codec.H264 || width<1024 || width>2048
                || height<480 || height>1080 || width<height || width%2!=0 || height%2!=0))
            throw new IllegalArgumentException("极核 AE4i 需要 1024–2048×480–1080 的偶数横屏 H.264");
        if(transport==Transport.TAILING_TCP && codec!=Codec.JPEG)throw new IllegalArgumentException("台铃TCP模式仅支持JPEG");
        if(width<64||height<64||width>2048||height>1920||(long)width*height>2100000||width%2!=0||height%2!=0)
            throw new IllegalArgumentException("宽高须为64–2048之间的偶数，总像素不超过2048×1024");
        int maxFps=transport==Transport.ZEEHO_AE4I?60:30;
        long maxBitrate=transport==Transport.ZEEHO_AE4I?30_000_000L:8_000_000L;
        if(fps<5||fps>maxFps||bitrate<250000||bitrate>maxBitrate||rotation%90!=0||rotation<0||rotation>270||scale==null||codec==null||transport==null||jpegQuality<30||jpegQuality>95)
            throw new IllegalArgumentException("帧率5–"+maxFps+"，码率250–"+(maxBitrate/1000)+"kbps，旋转0/90/180/270度");
        if(avcProfile!=com.example.carwithin.vendor.media.AvcProfile.BASELINE
                && avcProfile!=com.example.carwithin.vendor.media.AvcProfile.MAIN)
            throw new IllegalArgumentException("H.264 档位仅支持 Baseline 或 Main");
    }
    /** Output placement in display coordinates, independent of Android so scaling can be tested. */
    public float[] rect(int sourceWidth,int sourceHeight) {
        return rect(sourceWidth, sourceHeight, width, height);
    }

    float[] rect(int sourceWidth,int sourceHeight,int width,int height) {
        if(sourceWidth<=0||sourceHeight<=0)throw new IllegalArgumentException("源尺寸无效");
        int w=rotation%180==0?sourceWidth:sourceHeight,h=rotation%180==0?sourceHeight:sourceWidth;
        if(scale==Scale.STRETCH)return new float[]{0,0,width,height};
        float ratio=scale==Scale.FIT?Math.min((float)width/w,(float)height/h):Math.max((float)width/w,(float)height/h);
        float rw=w*ratio,rh=h*ratio;return new float[]{(width-rw)/2,(height-rh)/2,(width+rw)/2,(height+rh)/2};
    }
}
