package com.wifiview.nativelibs;

/**
 * 只保留 nativeGetVideoFormat 需要的参数结构体。
 * JNI 按字段名读写，所以类名、内部类名、字段名都不能改。
 */
public class StreamSelf {

    public static class VideoParams {
        public int stream_pass_ok;
        public int video_format;
        public int video_height;
        public int video_width;
    }
}
