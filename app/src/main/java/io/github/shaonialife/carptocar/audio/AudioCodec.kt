package io.github.shaonialife.carptocar.audio

/** 音频负载编码方式：决定采集后如何打包 RTP。 */
enum class AudioCodec {
    /** 裸 PCM（大端 s16），type=100 通路。 */
    PCM,

    /** AAC-LC 裸帧（无 ADTS/AU 头），type=102 通路。 */
    AAC_LC,
}
