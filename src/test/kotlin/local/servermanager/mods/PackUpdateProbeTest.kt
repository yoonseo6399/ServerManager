package local.servermanager

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.*

/** Observation only: it asserts nothing and runs only when PACK_PROBE_OUT names a file. Writes what the current code does for each scenario to PACK_PROBE_OUT (evidence). */
@EnabledIfEnvironmentVariable(named="PACK_PROBE_OUT",matches=".+")
class PackUpdateProbeTest {
    @TempDir lateinit var temp:Path
    private val lines=mutableListOf<String>()
    private fun note(s:String){lines+=s;println("PROBE $s")}
    private fun pack(h:PackServerHarness,minecraft:String=SamplePack.MC,loader:String=SamplePack.LOADER,corrupt:Boolean=false,missing:Boolean=false):ByteArray {
        val api=SamplePack.Download("mods/fabric-api-0.141.1+1.21.11.jar",SamplePack.jar("fabric-api",version="0.141.1"))
        val lithium=SamplePack.Download("mods/lithium-fabric-0.21.0+mc1.21.11.jar",SamplePack.jar("lithium",version="0.21.0"))
        val sodium=SamplePack.Download("mods/sodium-fabric-0.8.2+mc1.21.11.jar",SamplePack.jar("sodium","client"),server="unsupported")
        val ferrite=SamplePack.Download("mods/ferritecore-8.0.0-fabric.jar",SamplePack.jar("ferritecore"),server="optional")
        listOf(api,lithium,sodium,ferrite).forEach {h.importer.served[it.url]=it.bytes}
        if(corrupt)h.importer.served[lithium.url]=SamplePack.jar("lithium",version="tampered").copyOf(lithium.bytes.size)
        if(missing)h.importer.served.remove(ferrite.url)
        return SamplePack.archive(minecraft,loader,listOf(api,lithium,sodium,ferrite),mapOf(
            "overrides/config/lithium.properties" to "mixin.ai=false\n".toByteArray(),
            "overrides/config/ferritecore/mixin.toml" to "x=1\n".toByteArray(),
            "server-overrides/config/lithium.properties" to "mixin.ai=server\n".toByteArray(),
            "overrides/mods/extra-tools-2.0.jar" to SamplePack.jar("extra_tools"),
            "client-overrides/options.txt" to "fov=90".toByteArray(),
            "overrides/resourcepacks/pack.zip" to "rp".toByteArray(),
            "overrides/world/level.dat" to "MUST NOT APPLY".toByteArray(),
            "overrides/server.properties" to "MUST NOT APPLY".toByteArray(),
        ))
    }
    private fun scenario(name:String,action:(PackServerHarness,Map<String,ByteArray>)->Unit) {
        val h=PackServerHarness(temp.resolve(name).createDirectories())
        try {val protected=SamplePack.seed(h.base);note("== $name");action(h,protected)
            val intact=protected.all {(p,b)->h.base.resolve(p).readBytes().contentEquals(b)};note("protected world/config/backups intact=$intact")
        } catch(e:Throwable){note("THREW ${e.javaClass.simpleName}: ${e.message}")}
        finally {h.close()}
    }
    @Test fun probe() {
        scenario("same-version-replace") {h,_->
            h.updates.preview(h.id,pack(h).inputStream());val ready=h.waitFor("READY","FAILED");note("preview ${ready.phase}: ${ready.message}")
            ready.plan?.let {note("current=${it.currentMods} incoming=${it.incomingMods} excluded=${it.excludedClientMods} configs=${it.configFiles} warnings=${it.warnings}")}
            if(ready.phase=="READY"){h.updates.apply(h.id,PackUpdateRequest(ready.token,"replace",overwriteConfig=true));val done=h.waitFor("COMPLETE","FAILED");note("apply ${done.phase}: ${done.message}");done.plan?.supersededMods?.let {note("superseded=$it")}}
            note("mods after=${h.base.resolve("mods").listDirectoryEntries().map {it.name}.sorted()}")
            note("lithium.properties=${h.base.resolve("config/lithium.properties").readText().trim()}")
        }
        scenario("same-version-merge-default") {h,_->
            h.updates.preview(h.id,pack(h).inputStream());val ready=h.waitFor("READY","FAILED");note("preview ${ready.phase}: ${ready.message}")
            if(ready.phase=="READY"){h.updates.apply(h.id,PackUpdateRequest(ready.token,"merge"));val done=h.waitFor("COMPLETE","FAILED");note("apply ${done.phase}: ${done.message}");done.plan?.supersededMods?.let {note("superseded=$it")}}
            note("mods after=${h.base.resolve("mods").listDirectoryEntries().map {it.name}.sorted()}")
        }
        scenario("checksum-mismatch") {h,_->h.updates.preview(h.id,pack(h,corrupt=true).inputStream());val s=h.waitFor("READY","FAILED");note("preview ${s.phase}: ${s.message}")}
        scenario("download-404") {h,_->h.updates.preview(h.id,pack(h,missing=true).inputStream());val s=h.waitFor("READY","FAILED");note("preview ${s.phase}: ${s.message}")}
        scenario("apply-permission-denied-rollback") {h,_->
            h.updates.preview(h.id,pack(h).inputStream());val ready=h.waitFor("READY")
            val mods=h.base.resolve("mods");mods.toFile().setWritable(false)
            try {h.updates.apply(h.id,PackUpdateRequest(ready.token,"replace",overwriteConfig=true));val done=h.waitFor("COMPLETE","FAILED");note("apply ${done.phase}: ${done.message}");note("error=${done.error}")}
            finally {mods.toFile().setWritable(true)}
            note("lithium.properties restored=${h.base.resolve("config/lithium.properties").readText().trim()} ferrite config exists=${h.base.resolve("config/ferritecore/mixin.toml").exists()}")
            note("import.pending exists=${h.manager.root.resolve(h.id).resolve("import.pending").exists()}")
        }
        scenario("state-sync-failed") {h,_->
            h.updates.preview(h.id,pack(h).inputStream());val ready=h.waitFor("READY");h.manager.runtime(h.id).state="SYNC_FAILED"
            val r=runCatching {h.updates.apply(h.id,PackUpdateRequest(ready.token,"merge"))}
            note("apply refused=${r.exceptionOrNull()?.let {"${it.javaClass.simpleName}: ${it.message}"}}");val s=h.waitFor("READY","COMPLETE","FAILED");note("status ${s.phase} error=${s.error}")
        }
        scenario("different-minecraft-26.3") {h,_->
            val r=runCatching {h.updates.preview(h.id,pack(h,minecraft="26.3",loader="0.19.4").inputStream())};note("preview result=${r.exceptionOrNull()?.let {"${it.javaClass.simpleName}: ${it.message}"} ?: r.getOrNull()}")
            note("status after=${h.updates.status(h.id)}")
        }
        scenario("different-loader-0.19.4") {h,_->
            h.updates.preview(h.id,pack(h,loader="0.19.4").inputStream());val s=h.waitFor("READY","FAILED");note("preview ${s.phase}: warnings=${s.plan?.warnings}")
            h.updates.apply(h.id,PackUpdateRequest(s.token,"replace"));val done=h.waitFor("COMPLETE","FAILED");note("apply ${done.phase}: ${done.message}; instance loader now=${h.manager.instance(h.id).loaderVersion}")
        }
        System.getenv("PACK_PROBE_OUT")?.let {Path.of(it).also {p->p.parent.createDirectories()}.writeText(lines.joinToString("\n")+"\n")}
    }
}
