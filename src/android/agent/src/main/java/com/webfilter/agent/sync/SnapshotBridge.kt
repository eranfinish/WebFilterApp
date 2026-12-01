package com.webfilter.agent.sync

import com.webfilter.core.dto.HubJson as CoreJson
import com.webfilter.core.dto.SnapshotDto as CoreSnapshotDto
import com.webfilter.core.engine.HubSnapshot
import com.webfilter.core.dto.SyncMapper
import com.webfilter.hubclient.HubJson as WireJson
import com.webfilter.hubclient.SnapshotDto as WireSnapshotDto

/**
 * Two modules declare a `SnapshotDto`: :hub-client carries the settings as raw JSON (it knows nothing about the bundle) and
 * :core types them. This is the one place that crosses from one to the other, so every snapshot is read with :core's own
 * settings (its `@JsonNames` alternates) and mapped by :core's [SyncMapper].
 */
object SnapshotBridge {
    /** The raw snapshot text as the hub sent it; this is what user 0 keeps on disk (rule 3). */
    fun toJson(dto: WireSnapshotDto): String = WireJson.encodeToString(WireSnapshotDto.serializer(), dto)

    fun parse(json: String): CoreSnapshotDto = CoreJson.decodeFromString(CoreSnapshotDto.serializer(), json)

    fun toCore(dto: WireSnapshotDto): CoreSnapshotDto = parse(toJson(dto))

    fun toEngine(dto: CoreSnapshotDto): HubSnapshot = SyncMapper.fromDto(dto)
}
