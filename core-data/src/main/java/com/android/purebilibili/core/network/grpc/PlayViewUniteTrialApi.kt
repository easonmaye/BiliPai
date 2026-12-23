package com.android.purebilibili.core.network.grpc

import com.android.purebilibili.data.model.response.Dash
import com.android.purebilibili.data.model.response.DashAudio
import com.android.purebilibili.data.model.response.DashVideo
import com.android.purebilibili.data.model.response.FormatItem
import com.android.purebilibili.data.model.response.PlayUrlData

/**
 * 「无限试用会员画质」(实验性) 的 gRPC 实现。
 *
 * 对应 BiliRoamingX 的 TrialQualityPatch：
 * 1. 请求 PlayViewUnite 时在 vod 里带 is_need_trial = true，让服务端下发试看流；
 * 2. 解析响应时把 need_vip 的档位当作免费档位（needVip = false）交给上层，
 *    BiliPai 本身没有试看计时逻辑，因此不会在试看时长结束后停下。
 *
 * 只做协议编解码，开关与回退逻辑在 VideoRepository 里。
 */
object PlayViewUniteTrialApi {
    const val PLAY_VIEW_UNITE_PATH = "/bilibili.app.playerunite.v1.Player/PlayViewUnite"

    private const val FNVAL_DASH_ALL = 4048
    private const val SPMID_DETAIL = "united.player-video-detail.0.0"
    private const val FROM_SPMID = "0.0.0.0"

    suspend fun fetchTrialPlayUrl(bvid: String, cid: Long, qn: Int): PlayUrlData? {
        val request = buildPlayViewUniteTrialRequest(bvid, cid, qn)
        val reply = BiliGrpcClient.requestCancellable(
            path = PLAY_VIEW_UNITE_PATH,
            message = request,
            profile = BiliGrpcProfile.ANDROID_SEARCH,
        )
        return parsePlayViewUniteTrialReply(reply, qn)
    }

    internal fun buildPlayViewUniteTrialRequest(bvid: String, cid: Long, qn: Int): ByteArray {
        val vod = ProtoWire.message(
            ProtoWire.int64(2, cid),     // cid
            ProtoWire.int32(3, qn),      // qn
            ProtoWire.int32(5, FNVAL_DASH_ALL), // fnval
            ProtoWire.bool(8, true),     // fourk
            ProtoWire.bool(11, true),    // is_need_trial
        )
        return ProtoWire.message(
            ProtoWire.bytes(1, vod),                     // vod
            ProtoWire.string(2, SPMID_DETAIL),           // spmid
            ProtoWire.string(3, FROM_SPMID),             // from_spmid
            ProtoWire.string(5, bvid),                   // bvid
        )
    }

    internal fun parsePlayViewUniteTrialReply(bytes: ByteArray, requestedQn: Int): PlayUrlData? {
        val root = ProtoWire.parseFields(bytes)
        val vodInfo = root.fieldMessage(1)
        if (vodInfo.isEmpty()) return null

        val streams = vodInfo.repeatedMessages(5)
        val videos = mutableListOf<DashVideo>()
        val formats = mutableListOf<FormatItem>()

        for (stream in streams) {
            val info = stream.fieldMessage(1)
            val quality = info.varint(1).toInt()
            if (quality <= 0) continue
            val codecid = stream.fieldMessage(2).varint(4).toInt()
            formats += FormatItem(
                quality = quality,
                format = info.text(2),
                newDescription = info.text(11),
                description = info.text(3),
                displayDesc = info.text(12),
                superscript = info.text(13),
                // 补上 codec 名称，避免上层按编码做筛选/解码判断时丢掉轨道
                codecs = videoCodecNames(codecid),
                needLogin = info.truthy(7),
                // 试看：会员档位对上层表现为可播
                needVip = false,
            )
            val dashVideo = stream.fieldMessage(2)
            val baseUrl = dashVideo.text(1)
            if (baseUrl.isBlank()) continue
            videos += DashVideo(
                id = quality,
                baseUrl = baseUrl,
                backupUrl = dashVideo.textList(2).takeIf { it.isNotEmpty() },
                bandwidth = dashVideo.varint(3).toInt(),
                mimeType = "video/mp4",
                codecs = videoCodecString(codecid),
                width = dashVideo.varint(10).toInt(),
                height = dashVideo.varint(11).toInt(),
                frameRate = dashVideo.text(9),
                codecid = codecid,
            )
        }
        if (videos.isEmpty()) return null

        val audios = vodInfo.repeatedMessages(6).mapNotNull { item ->
            val id = item.varint(1).toInt()
            val baseUrl = item.text(2)
            if (baseUrl.isBlank()) return@mapNotNull null
            val codecid = item.varint(5).toInt()
            DashAudio(
                id = id,
                baseUrl = baseUrl,
                backupUrl = item.textList(3).takeIf { it.isNotEmpty() },
                bandwidth = item.varint(4).toInt(),
                mimeType = "audio/mp4",
                codecs = audioCodecString(id, codecid),
                codecid = codecid,
            )
        }

        val timelength = vodInfo.varint(3)
        val serverQuality = vodInfo.varint(1).toInt()
        // 只要目标档位在返回的流里，就按目标档位上报质量，避免上层判定“被服务端降级”
        val effectiveQuality = when {
            videos.any { it.id == requestedQn } -> requestedQn
            serverQuality > 0 -> serverQuality
            else -> videos.maxOf { it.id }
        }
        val ordered = formats.sortedByDescending { it.quality }

        return PlayUrlData(
            quality = effectiveQuality,
            format = vodInfo.text(2),
            timelength = timelength,
            acceptDescription = ordered.map { it.newDescription.ifBlank { it.description } },
            acceptQuality = ordered.map { it.quality },
            videoCodecid = vodInfo.varint(4).toInt(),
            dash = Dash(
                duration = (timelength / 1000L).toInt(),
                minBufferTime = 0f,
                video = videos,
                audio = audios,
            ),
            supportFormats = ordered,
        )
    }

    private fun videoCodecString(codecid: Int): String = when (codecid) {
        7 -> "avc1.640032"
        12 -> "hev1.1.6.L150.90"
        13 -> "av01.0.08M.08"
        else -> ""
    }

    private fun videoCodecNames(codecid: Int): List<String>? = when (codecid) {
        7 -> listOf("avc1")
        12 -> listOf("hev1")
        13 -> listOf("av01")
        else -> null
    }

    private fun audioCodecString(id: Int, codecid: Int): String = when {
        id == 30250 -> "ec-3"
        id == 30251 -> "fLaC"
        id == 30225 -> "ec-3"
        codecid == 5 -> "ec-3"
        else -> "mp4a.40.2"
    }
}

private fun List<ProtoWire.Field>.varint(number: Int): Long =
    firstOrNull { it.number == number }?.varint ?: 0L

private fun List<ProtoWire.Field>.truthy(number: Int): Boolean = varint(number) != 0L

private fun List<ProtoWire.Field>.text(number: Int): String =
    firstOrNull { it.number == number }?.let(ProtoWire::stringValue).orEmpty()

private fun List<ProtoWire.Field>.textList(number: Int): List<String> =
    filter { it.number == number }.map { ProtoWire.stringValue(it) }.filter { it.isNotBlank() }

private fun List<ProtoWire.Field>.fieldMessage(number: Int): List<ProtoWire.Field> =
    firstOrNull { it.number == number }?.let { ProtoWire.parseFields(it.bytes) }.orEmpty()

private fun List<ProtoWire.Field>.repeatedMessages(number: Int): List<List<ProtoWire.Field>> =
    filter { it.number == number }.map { ProtoWire.parseFields(it.bytes) }