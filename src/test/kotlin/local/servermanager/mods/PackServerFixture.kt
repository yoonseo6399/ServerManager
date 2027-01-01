package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.*

/**
 * Synthetic, fixture: an existing Fabric 1.21.11 / loader 0.19.3 server on a runner workspace,
 * and realistic Modrinth packs (downloads with sha1/sha512, overrides, server-overrides, client-only entries).
 * No network: pack downloads are served from memory through [FixtureImporter].
 */
internal object SamplePack {
    // A fixed time: ZipEntry takes the clock, and the same JAR built twice would differ when two seconds pass in between.
    private fun entry(name:String)=ZipEntry(name).apply {timeLocal=java.time.LocalDateTime.of(2026,1,1,0,0)}
    const val MC="1.21.11"
    const val LOADER="0.19.3"
    fun jar(id:String,environment:String="*",version:String="1"):ByteArray {
        val out=ByteArrayOutputStream();ZipOutputStream(out).use {zip->
            zip.putNextEntry(entry("fabric.mod.json"));zip.write("""{"schemaVersion":1,"id":"$id","version":"$version","environment":"$environment"}""".toByteArray());zip.closeEntry()
            zip.putNextEntry(entry("$id/Marker.class"));zip.write("$id-$version".toByteArray());zip.closeEntry()
        };return out.toByteArray()
    }
    /** One JAR that declares several mod IDs of its own, as bundles do. */
    fun bundle(vararg ids:String,version:String="1"):ByteArray {
        val out=ByteArrayOutputStream();ZipOutputStream(out).use {zip->
            zip.putNextEntry(entry("META-INF/neoforge.mods.toml"));zip.write(("modLoader=\"javafml\"\n"+ids.joinToString("") {"[[mods]]\nmodId=\"$it\"\nversion=\"$version\"\n"}).toByteArray());zip.closeEntry()
        };return out.toByteArray()
    }
    fun hex(algorithm:String,bytes:ByteArray)=MessageDigest.getInstance(algorithm).digest(bytes).joinToString("") {"%02x".format(it)}
    data class Download(val path:String,val bytes:ByteArray,val server:String="required",val url:String="https://cdn.modrinth.com/data/${UUID.randomUUID().toString().take(8)}/versions/v/${path.substringAfterLast('/')}",val declaredBytes:ByteArray=bytes)
    fun archive(minecraft:String=MC,loader:String=LOADER,downloads:List<Download>,entries:Map<String,ByteArray>,name:String="Sample Pack",version:String="2.0.0"):ByteArray {
        val mapper=jacksonObjectMapper()
        val files=downloads.map {d->mapOf("path" to d.path,"hashes" to mapOf("sha1" to hex("SHA-1",d.declaredBytes),"sha512" to hex("SHA-512",d.declaredBytes)),"env" to mapOf("client" to "required","server" to d.server),"downloads" to listOf(d.url),"fileSize" to d.declaredBytes.size)}
        val index=mapOf("formatVersion" to 1,"game" to "minecraft","versionId" to version,"name" to name,"files" to files,"dependencies" to mapOf("minecraft" to minecraft,"fabric-loader" to loader))
        val out=ByteArrayOutputStream();ZipOutputStream(out).use {zip->
            zip.putNextEntry(entry("modrinth.index.json"));zip.write(mapper.writeValueAsBytes(index));zip.closeEntry()
            entries.forEach {(path,bytes)->zip.putNextEntry(entry(path));zip.write(bytes);zip.closeEntry()}
        };return out.toByteArray()
    }
    /** The existing server before the update. Paths that must never change are returned with their bytes. */
    fun seed(base:Path):Map<String,ByteArray> {
        fun put(path:String,bytes:ByteArray){base.resolve(path).also {it.parent.createDirectories();it.writeBytes(bytes)}}
        put("mods/fabric-api-0.139.0+1.21.11.jar",jar("fabric-api",version="0.139.0"))
        put("mods/lithium-fabric-0.20.0+mc1.21.11.jar",jar("lithium",version="0.20.0"))
        put("mods/custom-tools-1.0.jar",jar("custom_tools"))
        put("mods/old-disabled.jar.disabled",jar("old_disabled"))
        put("mods/servermanager-sable-bridge-1.0.0.jar",jar("servermanager_sable_bridge"))
        put("config/lithium.properties","mixin.ai=true\n".toByteArray())
        put("config/fabric/indigo-renderer.properties","ambient-occlusion=true\n".toByteArray())
        val protected=mapOf(
            "world/level.dat" to "original-world".toByteArray(),"world/region/r.0.0.mca" to ByteArray(8192) {(it%251).toByte()},
            "world/playerdata/0000.dat" to "player".toByteArray(),"server.properties" to "server-port=25565\nmotd=Sample\n".toByteArray(),
            "whitelist.json" to "[]".toByteArray(),"backups/2026-12-20.zip" to "backup".toByteArray(),
        )
        protected.forEach {(p,b)->put(p,b)}
        return protected
    }
}

/** Replaces only the network GET; redirects, status, size bound, hashes and error text run through the production download path. */
internal open class FixtureImporter(manager:ServerManager,catalog:ModrinthCatalog):MrpackImporter(manager,catalog) {
    /** URL -> response body. A missing URL answers HTTP 404. */
    val served=java.util.concurrent.ConcurrentHashMap<String,ByteArray>()
    val requests=java.util.concurrent.CopyOnWriteArrayList<String>()
    override fun fetch(uri:java.net.URI):Fetched {
        requests+=uri.toString()
        val body=served[uri.toString()] ?: return Fetched(404,null,ByteArray(0).inputStream())
        return Fetched(200,null,body.inputStream())
    }
}

internal class PackServerHarness(val temp:Path) {
    val manager=ServerManager()
    val id:String
    val base:Path
    val updates:PackUpdates
    val importer:FixtureImporter
    private val mods:ModManagement
    /** Runs before each runner file request; throw to make exactly that request fail. */
    @Volatile var intercept:(WorkspaceRequest)->Unit={}
    init {
        val instance=manager.create(CreateRequest("pack-fixture-${UUID.randomUUID()}",SamplePack.LOADER,freePort(),512,loader="Fabric",minecraft=SamplePack.MC))["config"] as Instance
        id=instance.id;base=temp.resolve("runner-${UUID.randomUUID()}").createDirectories()
        manager.root.resolve(id).resolve("installed.ok").writeText("ok");manager.runtime(id).state="STOPPED"
        val api=object:ModrinthLookup {override fun versionsFromHashes(hashes:List<String>)=emptyMap<String,RinVersion>();override fun projects(ids:Collection<String>)=emptyList<RinProject>()}
        val catalog=ModrinthCatalog(api);importer=FixtureImporter(manager,catalog);mods=ModManagement(manager,catalog);updates=PackUpdates(manager,importer,catalog,mods)
        manager.instance(id).runnerId="runner"
        val workspace=RunnerWorkspace(base,temp.resolve("history-$id")){}
        manager.attachRemoteController(object:RemoteController {
            override fun supportsLiveFiles(instance:Instance)=true
            override fun workspace(instance:Instance,request:WorkspaceRequest)=
                jacksonObjectMapper().valueToTree<com.fasterxml.jackson.databind.JsonNode>(intercept(request).let {workspace.execute(request)})
            override fun start(instance:Instance)=error("not used");override fun stop(instance:Instance)=error("not used");override fun restart(instance:Instance)=error("not used");override fun command(instance:Instance,value:String)=error("not used")
        })
    }
    fun waitFor(vararg phases:String):PackUpdateStatus {
        val deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(30)
        while(updates.status(id)?.phase in setOf("PREPARING","APPLYING") && System.nanoTime()<deadline)Thread.sleep(10)
        val status=updates.status(id)!!
        check(status.phase in phases) {"expected ${phases.toList()} but was ${status.phase}: ${status.message}"}
        return status
    }
    /** With file sync ON, a runner edit leaves runner-edits.pending until the runner's edit copy is accepted centrally. No runner publishes here, so acknowledge it explicitly. */
    fun acknowledgeRunnerEdits(){manager.root.resolve(id).resolve("runner-edits.pending").deleteIfExists()}
    fun close(){updates.close();mods.close();importer.shutdown();manager.runtime(id).state="STOPPED";manager.runtime(id).remotePid=null;manager.shutdown();manager.root.resolve(id).toFile().deleteRecursively()}
}
