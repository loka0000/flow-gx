package io.github.aedev.flow.player.dlna

import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** A renderer's AVTransport actions over SOAP. Every call blocks, so callers run them off the main thread. */
internal class DlnaTransport(
    private val http: OkHttpClient,
) {
    fun setUri(
        device: DlnaDevice,
        uri: String,
        metadata: String,
    ) {
        send(
            device,
            "SetAVTransportURI",
            "<InstanceID>0</InstanceID>" +
                "<CurrentURI>${CastXml.escape(uri)}</CurrentURI>" +
                "<CurrentURIMetaData>${CastXml.escape(metadata)}</CurrentURIMetaData>",
        )
    }

    fun play(device: DlnaDevice) = send(device, "Play", "<InstanceID>0</InstanceID><Speed>1</Speed>")

    fun pause(device: DlnaDevice) = send(device, "Pause", "<InstanceID>0</InstanceID>")

    fun stop(device: DlnaDevice) = send(device, "Stop", "<InstanceID>0</InstanceID>")

    fun seek(
        device: DlnaDevice,
        positionSeconds: Long,
    ) {
        val hours = positionSeconds / 3600
        val minutes = (positionSeconds % 3600) / 60
        val seconds = positionSeconds % 60
        val target = String.format("%02d:%02d:%02d", hours, minutes, seconds)
        send(device, "Seek", "<InstanceID>0</InstanceID><Unit>REL_TIME</Unit><Target>$target</Target>")
    }

    /** The renderer's transport state (PLAYING, PAUSED_PLAYBACK, STOPPED, …), or null when it didn't answer. */
    fun state(device: DlnaDevice): String? =
        runCatching {
            val response = sendWithResponse(device, "GetTransportInfo", "<InstanceID>0</InstanceID>")
            Regex("<CurrentTransportState>([^<]+)</CurrentTransportState>").find(response)?.groupValues?.get(1)
        }.getOrNull()

    fun position(device: DlnaDevice): CastPosition =
        CastXml.positionInfo(sendWithResponse(device, "GetPositionInfo", "<InstanceID>0</InstanceID>"))

    /** Same as [seek] but with the ABS_TIME unit; some renderers reject REL_TIME and accept only this. */
    fun seekAbsTime(
        device: DlnaDevice,
        positionSeconds: Long,
    ) {
        val hours = positionSeconds / 3600
        val minutes = (positionSeconds % 3600) / 60
        val seconds = positionSeconds % 60
        val target = String.format("%02d:%02d:%02d", hours, minutes, seconds)
        send(device, "Seek", "<InstanceID>0</InstanceID><Unit>ABS_TIME</Unit><Target>$target</Target>")
    }

    /** The renderer's master volume (0-100), or null when it has no RenderingControl or didn't answer. */
    fun volume(device: DlnaDevice): Int? =
        runCatching {
            val response =
                renderingControlRequest(device, "GetVolume", "<InstanceID>0</InstanceID><Channel>Master</Channel>")
                    ?: return null
            Regex("<CurrentVolume>(\\d+)</CurrentVolume>").find(response)?.groupValues?.get(1)?.toInt()
        }.getOrNull()

    /** Sets the renderer's master volume. No-op on renderers without RenderingControl. */
    fun setVolume(
        device: DlnaDevice,
        volume: Int,
    ) {
        val url = device.renderingControlUrl
        if (url.isBlank()) return
        http
            .newCall(
                Request
                    .Builder()
                    .url(url)
                    .addHeader("SOAPAction", "\"$RENDERING_CONTROL#SetVolume\"")
                    .post(
                        CastXml
                            .soapEnvelope(
                                "SetVolume",
                                RENDERING_CONTROL,
                                "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>${volume.coerceIn(0, 100)}</DesiredVolume>",
                            ).toRequestBody(SOAP_TYPE),
                    ).build(),
            ).execute()
            .use { response ->
                if (!response.isSuccessful) {
                    throw IllegalStateException("SOAP $RENDERING_CONTROL#SetVolume failed (${response.code})")
                }
            }
    }

    private fun renderingControlRequest(
        device: DlnaDevice,
        action: String,
        args: String,
    ): String? {
        val url = device.renderingControlUrl
        if (url.isBlank()) return null
        return http
            .newCall(
                Request
                    .Builder()
                    .url(url)
                    .addHeader("SOAPAction", "\"$RENDERING_CONTROL#$action\"")
                    .post(CastXml.soapEnvelope(action, RENDERING_CONTROL, args).toRequestBody(SOAP_TYPE))
                    .build(),
            ).execute()
            .use { response -> response.body?.string() }
    }

    private fun send(
        device: DlnaDevice,
        action: String,
        args: String,
    ) {
        if (device.avTransportUrl.isBlank()) {
            Log.w(TAG, "sendSoap: empty control URL, skipping")
            return
        }
        http.newCall(request(device, action, args)).execute().use { response ->
            if (!response.isSuccessful) {
                val responseBody = response.body?.string().orEmpty()
                throw IllegalStateException("SOAP ${AV_TRANSPORT}#$action failed (${response.code}): $responseBody")
            }
        }
    }

    /**
     * gx8: a raw AVTransport exchange that logs the request and the renderer's own answer, so a
     * command the TV silently ignores shows up in a logcat instead of only being suspected.
     */
    fun raw(
        device: DlnaDevice,
        action: String,
        args: String,
    ): String =
        runCatching {
            http.newCall(request(device, action, args)).execute().use { response ->
                val body = response.body?.string().orEmpty()
                val answer = "HTTP ${response.code} ${body.take(500)}"
                CastLog.i(SOAP_LOG_TAG, "$action $args -> $answer")
                answer
            }
        }.getOrElse { e ->
            val answer = "FAILED ${e.message}"
            CastLog.w(SOAP_LOG_TAG, "$action $args -> $answer")
            answer
        }

    /** gx8: a Seek in [unit] (ABS_TIME or REL_TIME), answered and logged verbatim. */
    fun seekRaw(
        device: DlnaDevice,
        unit: String,
        positionSeconds: Long,
    ): String =
        raw(
            device,
            "Seek",
            "<InstanceID>0</InstanceID><Unit>$unit</Unit><Target>${clock(positionSeconds)}</Target>",
        )

    private fun clock(totalSeconds: Long): String =
        String.format("%02d:%02d:%02d", totalSeconds / 3600, (totalSeconds % 3600) / 60, totalSeconds % 60)

    private fun sendWithResponse(
        device: DlnaDevice,
        action: String,
        args: String,
    ): String = http.newCall(request(device, action, args)).execute().use { response -> response.body?.string() ?: "" }

    private fun request(
        device: DlnaDevice,
        action: String,
        args: String,
    ): Request =
        Request
            .Builder()
            .url(device.avTransportUrl)
            .addHeader("SOAPAction", "\"$AV_TRANSPORT#$action\"")
            .post(CastXml.soapEnvelope(action, AV_TRANSPORT, args).toRequestBody(SOAP_TYPE))
            .build()

    private companion object {
        const val TAG = "DlnaCastManager"
        const val SOAP_LOG_TAG = "DlnaSoap"
        const val AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1"
        const val RENDERING_CONTROL = "urn:schemas-upnp-org:service:RenderingControl:1"
        val SOAP_TYPE = "text/xml; charset=\"utf-8\"".toMediaType()
    }
}
