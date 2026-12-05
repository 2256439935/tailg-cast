package com.tailg.probe;

public class Config {
    public static final int REV_PORT_VIDEO = 15456;
    public static final int REV_PORT_HEART = 15457;
    public static final int REV_PORT_BIZ = 17818;

    public enum ProductShape {
        T4(4, 480, 272),
        T7(7, 1024, 600);

        public final int shapeId, width, height;
        ProductShape(int id, int w, int h){
            shapeId=id;width=w;height=h;
        }
    }

    public enum EncoderType { JPEG, H264 }

    public enum CastPreset {
        TAILG_43_INCH(
                "台铃4.3寸正向",
                480,272,20,1000,
                EncoderType.JPEG,
                ProductShape.T4,
                "192.168.1.1",
                false
        ),
        TAILG_7INCH_CANGQIONG(
                "台铃7寸【苍穹26X反向CarPlay】",
                1024,600,30,2000,
                EncoderType.H264,
                ProductShape.T7,
                "192.168.7.1",
                true
        );

        public final String name;
        public final int width,height,fps,bitrate;
        public final EncoderType encoderType;
        public final ProductShape shape;
        public final String defaultGateway;
        public final boolean isReverseMode;

        CastPreset(String name,int w,int h,int fps,int br,EncoderType e,ProductShape s,String gw,boolean rev){
            this.name=name;
            this.width=w;
            this.height=h;
            this.fps=fps;
            this.bitrate=br;
            this.encoderType=e;
            this.shape=s;
            this.defaultGateway=gw;
            this.isReverseMode=rev;
        }
    }
}
