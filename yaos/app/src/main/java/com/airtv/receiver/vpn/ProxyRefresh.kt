package com.airtv.receiver.vpn

import java.io.IOException
import java.io.InterruptedIOException

internal class ProxyRefresh(
    private val download: () -> List<VlessProfile>,
    private val saved: () -> List<VlessProfile>,
    private val scan: (List<VlessProfile>) -> List<CheckedProxy>,
) {
    enum class Source { SUBSCRIPTION, NO_SERVERS, DOWNLOAD_FAILED, CHECK_FAILED }

    class Result(val source: Source, val ranked: List<CheckedProxy>)

    fun run(): Result {
        val fresh = try {
            download()
        } catch (_: VlessProfile.NoServers) {
            return recover(Source.NO_SERVERS)
        } catch (_: IllegalArgumentException) {
            return recover(Source.DOWNLOAD_FAILED)
        } catch (error: IOException) {
            if (Thread.currentThread().isInterrupted) throw error
            return recover(Source.DOWNLOAD_FAILED)
        }
        val checked = scan(fresh)
        if (checked.isNotEmpty()) return Result(Source.SUBSCRIPTION, checked)
        return recover(Source.CHECK_FAILED, fresh)
    }

    private fun recover(source: Source, attempted: List<VlessProfile> = emptyList()): Result {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
        val seen = attempted.mapTo(mutableSetOf()) { it.copy(name = "") }
        val remaining = saved().filter { !it.isPlaceholder && seen.add(it.copy(name = "")) }
        return Result(source, if (remaining.isEmpty()) emptyList() else scan(remaining))
    }
}
