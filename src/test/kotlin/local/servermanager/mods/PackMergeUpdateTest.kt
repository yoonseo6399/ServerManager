package local.servermanager

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.*
import kotlin.test.*

/** Same-Minecraft mrpack update of a Fabric 1.21.11 / 0.19.3 server on a runner workspace (synthetic fixture). */
class PackMergeUpdateTest {
    @TempDir lateinit var temp:Path
    private fun zip(vararg entries:Pair<String,ByteArray>,stored:Boolean=false):ByteArray {
        val out=ByteArrayOutputStream();ZipOutputStream(out).use {zip->entries.forEach {(name,bytes)->
            val entry=ZipEntry(name)
            if(stored){entry.method=ZipEntry.STORED;entry.size=bytes.size.toLong();entry.compressedSize=bytes.size.toLong();entry.crc=java.util.zip.CRC32().apply {update(bytes)}.value}
            zip.putNextEntry(entry);zip.write(bytes);zip.closeEntry()
        }};return out.toByteArray()
    }
    private fun ids(bytes:ByteArray,chunk:Int=1000)=ModIdentity.ids(bytes.size.toLong()) {offset,length->bytes.copyOfRange(offset.toInt(),minOf(bytes.size,offset.toInt()+minOf(length,chunk)))}
    private fun fabric(json:String)=zip("fabric.mod.json" to json.toByteArray(),"a/B.class" to ByteArray(3000) {it.toByte()})

    @Test fun `mod identity reads only complete unambiguous metadata and fails closed`() {
        assertEquals(setOf("lithium"),ids(fabric("""{"id":"lithium","version":"1","provides":["lithium_api"]}""")).ids)
        assertEquals(setOf("lithium_api"),ids(fabric("""{"id":"lithium","provides":["lithium_api"]}""")).provides)
        assertEquals(setOf("lithium"),ids(zip("fabric.mod.json" to """{"id":"lithium"}""".toByteArray(),stored=true)).ids,"stored entries are read")
        assertEquals(setOf("create","ponder"),ids(zip("META-INF/neoforge.mods.toml" to "modLoader=\"javafml\"\n[[mods]]\nmodId=\"create\"\n[[mods]]\nmodId=\"ponder\"\n".toByteArray())).ids)
        assertEquals(setOf("qmod"),ids(zip("quilt.mod.json" to """{"quilt_loader":{"id":"qmod","provides":[{"id":"q_api"}]}}""".toByteArray())).ids)
        val valid=fabric("""{"id":"lithium"}""")
        // Each case must be unidentified, never a partial identity.
        val cases=mapOf(
            "no metadata" to zip("a/B.class" to ByteArray(10)),
            "invalid id" to fabric("""{"id":"Bad ID!"}"""),
            "missing id" to fabric("""{"version":"1"}"""),
            "trailing JSON" to fabric("""{"id":"lithium"} {"id":"other"}"""),
            "duplicate JSON key" to fabric("""{"id":"lithium","id":"other"}"""),
            "one invalid provides" to fabric("""{"id":"lithium","provides":["ok","NOT OK"]}"""),
            "toml with one invalid modId" to zip("META-INF/mods.toml" to "[[mods]]\nmodId=\"create\"\n[[mods]]\nmodId=\"Bad\"\n".toByteArray()),
            "truncated archive" to valid.copyOf(valid.size-10),
            "bytes appended after end record" to valid+byteArrayOf(1,2,3),
            "prefixed bytes shift every offset" to byteArrayOf(9,9,9,9)+valid,
            "metadata payload corrupted (CRC)" to valid.copyOf().also {b->val at=String(b,Charsets.ISO_8859_1).indexOf("fabric.mod.json")+"fabric.mod.json".length+2;b[at]=(b[at].toInt() xor 0x55).toByte()},
        )
        cases.forEach {(name,bytes)->assertFalse(ids(bytes).known,"$name must be unidentified")}
        // Two metadata files with the same name in one archive: built by hand from two single-entry archives.
        assertFalse(ids(duplicateEntryArchive()).known,"duplicate metadata entry must be unidentified")
    }
    /** A valid ZIP structure whose central directory lists fabric.mod.json twice with different contents. */
    private fun duplicateEntryArchive():ByteArray {
        fun le16(v:Int)=byteArrayOf(v.toByte(),(v shr 8).toByte())
        fun le32(v:Long)=byteArrayOf(v.toByte(),(v shr 8).toByte(),(v shr 16).toByte(),(v shr 24).toByte())
        val name="fabric.mod.json".toByteArray();val out=ByteArrayOutputStream();val central=ByteArrayOutputStream()
        listOf("""{"id":"one"}""","""{"id":"two"}""").forEach {text->
            val data=text.toByteArray();val crc=java.util.zip.CRC32().apply {update(data)}.value;val offset=out.size().toLong()
            out.write(le32(0x04034b50));out.write(le16(20));out.write(le16(0));out.write(le16(0));out.write(le16(0));out.write(le16(0));out.write(le32(crc));out.write(le32(data.size.toLong()));out.write(le32(data.size.toLong()));out.write(le16(name.size));out.write(le16(0));out.write(name);out.write(data)
            central.write(le32(0x02014b50));central.write(le16(20));central.write(le16(20));central.write(le16(0));central.write(le16(0));central.write(le16(0));central.write(le16(0));central.write(le32(crc));central.write(le32(data.size.toLong()));central.write(le32(data.size.toLong()));central.write(le16(name.size));central.write(le16(0));central.write(le16(0));central.write(le16(0));central.write(le16(0));central.write(le32(0));central.write(le32(offset));central.write(name)
        }
        val start=out.size().toLong();out.write(central.toByteArray())
        out.write(le32(0x06054b50));out.write(le16(0));out.write(le16(0));out.write(le16(2));out.write(le16(2));out.write(le32(central.size().toLong()));out.write(le32(start));out.write(le16(0))
        return out.toByteArray().also {bytes->assertEquals(2,java.util.zip.ZipInputStream(bytes.inputStream()).use {z->generateSequence {z.nextEntry}.count()},"fixture is a readable archive")}
    }

    private fun pack(h:PackServerHarness):ByteArray {
        val api=SamplePack.Download("mods/fabric-api-0.141.1+1.21.11.jar",SamplePack.jar("fabric-api",version="0.141.1"))
        val lithium=SamplePack.Download("mods/lithium-fabric-0.21.0+mc1.21.11.jar",SamplePack.jar("lithium",version="0.21.0"))
        val sodium=SamplePack.Download("mods/sodium-fabric-0.8.2+mc1.21.11.jar",SamplePack.jar("sodium","client"),server="unsupported")
        val disabledAgain=SamplePack.Download("mods/old-disabled-2.0.jar",SamplePack.jar("old_disabled",version="2"))
        listOf(api,lithium,sodium,disabledAgain).forEach {h.importer.served[it.url]=it.bytes}
        return SamplePack.archive(downloads=listOf(api,lithium,sodium,disabledAgain),entries=mapOf(
            "overrides/config/lithium.properties" to "mixin.ai=false\n".toByteArray(),"server-overrides/config/lithium.properties" to "mixin.ai=server\n".toByteArray(),
            "overrides/config/newmod/settings.json" to "{}".toByteArray(),"overrides/world/level.dat" to "MUST NOT APPLY".toByteArray(),"overrides/server.properties" to "MUST NOT APPLY".toByteArray(),
        ))
    }
    private fun harness(action:(PackServerHarness,Map<String,ByteArray>)->Unit) {val h=PackServerHarness(temp.resolve("h-${System.nanoTime()}").createDirectories());try {action(h,SamplePack.seed(h.base))} finally {h.close()}}
    private fun intact(h:PackServerHarness,protected:Map<String,ByteArray>)=protected.forEach {(p,b)->assertContentEquals(b,h.base.resolve(p).readBytes(),"$p must be preserved")}
    private fun mods(h:PackServerHarness)=h.base.resolve("mods").listDirectoryEntries().map {it.name}.sorted()

    @Test fun `merge replaces only metadata-identified older copies and keeps custom unidentified disabled and decoy files`() = harness {h,protected->
        // A decoy whose name looks like lithium but whose metadata is a different mod; an unreadable jar; and a renamed jar with a real duplicate ID.
        h.base.resolve("mods/lithium-fabric-0.19.0+mc1.21.11.jar").writeBytes(SamplePack.jar("lithium_addon"))
        h.base.resolve("mods/broken-unknown.jar").writeBytes("not a zip".toByteArray())
        h.base.resolve("mods/renamed-api.jar").writeBytes(SamplePack.jar("fabric-api",version="0.138"))
        h.updates.preview(h.id,pack(h).inputStream());val ready=h.waitFor("READY")
        val plan=ready.plan!!
        assertEquals(listOf("mods/fabric-api-0.139.0+1.21.11.jar","mods/lithium-fabric-0.20.0+mc1.21.11.jar","mods/renamed-api.jar"),plan.supersededMods.map {it.existing})
        assertTrue("mods/broken-unknown.jar" in plan.unidentifiedMods)
        assertTrue(plan.warnings.any {"old-disabled.jar.disabled" in it && "활성" in it},plan.warnings.toString())
        assertEquals(listOf("mods/old-disabled-2.0.jar"),plan.heldBackMods,"a merge must not turn a disabled mod on again")
        assertEquals("Fabric 0.19.3 · Minecraft 1.21.11",plan.server);assertNull(plan.applyBlocker)
        h.updates.apply(h.id,PackUpdateRequest(ready.token,"merge"));val done=h.waitFor("COMPLETE")
        assertEquals(listOf("broken-unknown.jar","custom-tools-1.0.jar","fabric-api-0.141.1+1.21.11.jar","lithium-fabric-0.19.0+mc1.21.11.jar","lithium-fabric-0.21.0+mc1.21.11.jar","old-disabled.jar.disabled","servermanager-sable-bridge-1.0.0.jar"),mods(h))
        assertEquals("mixin.ai=true\n",h.base.resolve("config/lithium.properties").readText(),"config is preserved unless explicitly chosen")
        assertEquals("pack-updates/${ready.token}/backup",done.backup);assertFalse(done.message.contains(h.manager.root.toString()),"no absolute manager path in UI text")
        val backup=h.manager.root.resolve(done.backup!!)
        listOf("fabric-api-0.139.0+1.21.11.jar","lithium-fabric-0.20.0+mc1.21.11.jar","renamed-api.jar").forEach {assertTrue(backup.resolve("mods/$it").exists(),"$it backed up")}
        intact(h,protected);assertFalse(h.manager.root.resolve(h.id).resolve("import.pending").exists())
    }
    @Test fun `merge can keep superseded copies when the user opts out and replace with config follows server overrides`() = harness {h,protected->
        h.updates.preview(h.id,pack(h).inputStream());val first=h.waitFor("READY")
        h.updates.apply(h.id,PackUpdateRequest(first.token,"merge",replaceSuperseded=false));h.waitFor("COMPLETE");h.acknowledgeRunnerEdits()
        assertTrue("fabric-api-0.139.0+1.21.11.jar" in mods(h) && "fabric-api-0.141.1+1.21.11.jar" in mods(h))
        h.updates.preview(h.id,pack(h).inputStream());val second=h.waitFor("READY")
        h.updates.apply(h.id,PackUpdateRequest(second.token,"replace",overwriteConfig=true));h.waitFor("COMPLETE")
        assertEquals(listOf("fabric-api-0.141.1+1.21.11.jar","lithium-fabric-0.21.0+mc1.21.11.jar","old-disabled-2.0.jar","servermanager-sable-bridge-1.0.0.jar"),mods(h))
        assertEquals("mixin.ai=server\n",h.base.resolve("config/lithium.properties").readText());assertEquals("ambient-occlusion=true\n",h.base.resolve("config/fabric/indigo-renderer.properties").readText())
        intact(h,protected)
    }
    private fun id(vararg ids:String,provides:Set<String> = emptySet())=ModIdentity.Identity(ids.toSet(),provides)
    /** Overlap decisions without files: the plan a preview would build for these identities. */
    private fun plan(existing:Map<String,ModIdentity.Identity>,incoming:Map<String,ModIdentity.Identity>,client:List<String> = emptyList()):PackUpdatePlan {
        val warnings=mutableListOf<String>();val current=existing.keys.toList()
        return PackUpdatePlan(PackPlan("p","1",SamplePack.MC,SamplePack.LOADER,emptyList(),emptyList(),emptyList(),"Fabric"),current,incoming.keys.toList(),emptyList(),client,emptyList(),warnings,
            PackUpdatePaths.conflicts(existing,incoming,warnings::add),heldBackMods=PackUpdatePaths.heldBack(current,existing,incoming,warnings::add))
    }
    private fun removes(plan:PackUpdatePlan,exclude:Boolean=true)=PackUpdatePaths.changes(plan,PackUpdateRequest("t","merge",excludeClientOnly=exclude)).second
    private fun missing(plan:PackUpdatePlan,exclude:Boolean=true)=PackUpdatePaths.overlaps(plan,PackUpdateRequest("t","merge",excludeClientOnly=exclude)).associate {it.existing to it.missing}
    @Test fun `an older file with several mod IDs is replaced only when installed active files provide all of them`() {
        val old=mapOf("mods/old.jar" to id("a","b"))
        plan(old,mapOf("mods/new.jar" to id("a","b","c"))).let {assertEquals(setOf("mods/old.jar"),removes(it));assertEquals(listOf("a","b"),it.supersededMods.map {row->row.modId})}
        assertEquals(setOf("mods/old.jar"),removes(plan(old,mapOf("mods/a.jar" to id("a"),"mods/b.jar" to id("b")))),"two files together cover it")
        // Everything below covers only a: the older file stays and b is named as missing.
        val partial=mapOf(
            "one ID only" to plan(old,mapOf("mods/a.jar" to id("a"))),
            "alias" to plan(old,mapOf("mods/a.jar" to id("a",provides=setOf("b")))),
            "disabled pack file" to plan(old,mapOf("mods/a.jar" to id("a"),"mods/b.jar.disabled" to id("b"))),
            "unidentified pack file" to plan(old,mapOf("mods/a.jar" to id("a"),"mods/b.jar" to id())),
            "excluded client-only file" to plan(old,mapOf("mods/a.jar" to id("a"),"mods/b.jar" to id("b")),client=listOf("mods/b.jar")),
            "held back file" to plan(old,mapOf("mods/a.jar" to id("a"),"mods/b.jar" to id("b","x"))).let {it.copy(heldBackMods=listOf("mods/b.jar"))},
        )
        partial.forEach {(name,plan)->assertEquals(emptySet(),removes(plan),name);assertEquals(mapOf("mods/old.jar" to setOf("b")),missing(plan),name)}
        partial.getValue("excluded client-only file").let {assertEquals(setOf("mods/old.jar"),removes(it,exclude=false),"the client-only file counts once the user installs it")}
    }
    @Test fun `aliases disabled files and files the pack overwrites are never removed by a merge`() {
        val alias=plan(mapOf("mods/old.jar" to id("a")),mapOf("mods/new.jar" to id("n",provides=setOf("a"))))
        assertEquals(emptySet(),removes(alias));assertEquals(emptyList(),alias.supersededMods);assertTrue(alias.warnings.any {"provides" in it},alias.warnings.toString())
        val disabled=plan(mapOf("mods/old.jar.disabled" to id("a")),mapOf("mods/new.jar" to id("a")))
        assertEquals(listOf("mods/new.jar"),disabled.heldBackMods);assertEquals(emptySet<String>() to emptySet<String>(),PackUpdatePaths.changes(disabled,PackUpdateRequest("t","merge")))
        assertEquals(setOf("mods/new.jar") to setOf("mods/old.jar.disabled"),PackUpdatePaths.changes(disabled,PackUpdateRequest("t","replace")),"replacing with the pack's list stays an explicit choice")
        // The mod is active in another file, so an update of it does not turn anything on.
        val active=plan(mapOf("mods/old.jar" to id("a"),"mods/older.jar.disabled" to id("a")),mapOf("mods/new.jar" to id("a")))
        assertEquals(emptyList(),active.heldBackMods);assertEquals(setOf("mods/old.jar"),removes(active))
        // The same name is kept on the server only because the pack's file is excluded; it still counts as an existing file.
        val same=plan(mapOf("mods/x.jar" to id("a")),mapOf("mods/x.jar" to id("a"),"mods/y.jar" to id("a")),client=listOf("mods/x.jar"))
        assertEquals(setOf("mods/x.jar"),removes(same));assertEquals(emptySet(),removes(same,exclude=false))
    }
    private fun archive(h:PackServerHarness,vararg files:Pair<String,ByteArray>)=files.map {(path,bytes)->SamplePack.Download(path,bytes)}.also {all->all.forEach {h.importer.served[it.url]=it.bytes}}.let {SamplePack.archive(downloads=it,entries=mapOf("overrides/config/lithium.properties" to "mixin.ai=false\n".toByteArray()))}
    private fun files(h:PackServerHarness)=listOf("mods","config").flatMap {root->Files.walk(h.base.resolve(root)).use {all->all.filter {it.isRegularFile()}.toList()}}.associate {h.base.relativize(it).invariantSeparatorsPathString to it}
    private fun edits(h:PackServerHarness)=h.manager.root.resolve(h.id).resolve("runner-edits.pending")
    private fun marker(h:PackServerHarness)=h.manager.root.resolve(h.id).resolve("import.pending")
    @Test fun `a partly covered bundle is refused before any change and names the IDs`() = harness {h,protected->
        h.base.resolve("mods/bundle-1.jar").writeBytes(SamplePack.bundle("bundle_core","bundle_extra"))
        h.updates.preview(h.id,archive(h,"mods/core-2.jar" to SamplePack.jar("bundle_core",version="2")).inputStream());val ready=h.waitFor("READY")
        assertTrue(ready.plan!!.warnings.any {"bundle-1.jar" in it && "bundle_extra" in it},ready.plan.warnings.toString())
        val before=files(h).mapValues {it.value.readBytes()}
        val refused=assertFailsWith<PackStepException>{h.updates.apply(h.id,PackUpdateRequest(ready.token,"merge"))}
        assertEquals("MOD_ID_CONFLICT",refused.code);listOf("bundle-1.jar","bundle_core","bundle_extra","core-2.jar").forEach {assertContains(refused.message!!,it)}
        val kept=h.updates.status(h.id)!!;assertEquals("READY",kept.phase);assertEquals("MOD_ID_CONFLICT",kept.error!!.code);assertEquals("mods/bundle-1.jar",kept.error.file);assertEquals("NOT_STARTED",kept.error.rollback)
        assertEquals(before.keys,files(h).keys);before.forEach {(p,b)->assertContentEquals(b,h.base.resolve(p).readBytes(),p)}
        assertFalse(marker(h).exists());assertFalse(edits(h).exists(),"nothing was handed to the runner")
        // The preview stays usable: replacing with the pack's list is still possible.
        h.updates.apply(h.id,PackUpdateRequest(ready.token,"replace"));h.waitFor("COMPLETE")
        assertEquals(listOf("core-2.jar","servermanager-sable-bridge-1.0.0.jar"),mods(h));intact(h,protected)
    }
    @Test fun `an existing file whose name differs only in case is never overwritten without a backup`() = harness {h,protected->
        h.base.resolve("mods/Library.jar").writeBytes("unreadable".toByteArray())
        h.updates.preview(h.id,archive(h,"mods/library.jar" to SamplePack.jar("library")).inputStream());val ready=h.waitFor("READY");val before=files(h).mapValues {it.value.readBytes()}
        val refused=assertFailsWith<PackStepException>{h.updates.apply(h.id,PackUpdateRequest(ready.token,"merge"))}
        assertEquals("NAME_COLLISION",refused.code);assertContains(refused.message!!,"mods/Library.jar");assertContains(refused.message!!,"mods/library.jar")
        assertEquals("READY",h.updates.status(h.id)!!.phase);assertFalse(marker(h).exists());assertFalse(edits(h).exists())
        assertEquals(before.keys,files(h).keys);before.forEach {(p,b)->assertContentEquals(b,h.base.resolve(p).readBytes(),p)}
        // Replacing removes the old file first, so it is in the backup.
        h.updates.apply(h.id,PackUpdateRequest(ready.token,"replace"));val done=h.waitFor("COMPLETE")
        assertEquals("unreadable",h.manager.root.resolve(done.backup!!).resolve("mods/Library.jar").readText());assertContentEquals(SamplePack.jar("library"),h.base.resolve("mods/library.jar").readBytes())
        assertEquals(listOf("library.jar","servermanager-sable-bridge-1.0.0.jar"),mods(h));intact(h,protected)
        // Folders count as part of the name, config files are treated alike, and an exact match is an ordinary overwrite.
        assertEquals(listOf("config/Lib/a.toml" to "config/lib/A.toml"),PackUpdatePaths.nameCollisions(setOf("config/Lib/a.toml","mods/x.jar"),setOf("config/lib/A.toml","mods/x.jar"),emptySet()))
        assertFalse(PackUpdatePaths.allowed("mods/ServerManager-Sable-Bridge-9.jar"),"the managed bridge is never replaced under another spelling")
    }
    @Test fun `a mods folder of another spelling is reported instead of being read as empty`() = harness {h,_->
        val moved=h.base.resolve("moved");Files.move(h.base.resolve("mods"),moved);Files.move(moved,h.base.resolve("Mods"));val before=h.base.resolve("Mods").listDirectoryEntries().map {it.name}.sorted()
        h.updates.preview(h.id,pack(h).inputStream());val failed=h.waitFor("FAILED")
        assertEquals("NAME_COLLISION",failed.error!!.code);assertEquals("Mods",failed.error.file);assertEquals(before,h.base.resolve("Mods").listDirectoryEntries().map {it.name}.sorted())
    }
    @Test fun `a bundle is replaced by the files that together provide its IDs`() = harness {h,protected->
        h.base.resolve("mods/bundle-1.jar").writeBytes(SamplePack.bundle("bundle_core","bundle_extra"))
        h.updates.preview(h.id,archive(h,"mods/core-2.jar" to SamplePack.jar("bundle_core",version="2"),"mods/extra-2.jar" to SamplePack.jar("bundle_extra",version="2")).inputStream());val ready=h.waitFor("READY")
        h.updates.apply(h.id,PackUpdateRequest(ready.token,"merge"));val done=h.waitFor("COMPLETE")
        assertFalse("bundle-1.jar" in mods(h));assertTrue(mods(h).containsAll(listOf("core-2.jar","extra-2.jar","custom-tools-1.0.jar")))
        assertContentEquals(SamplePack.bundle("bundle_core","bundle_extra"),h.manager.root.resolve(done.backup!!).resolve("mods/bundle-1.jar").readBytes());intact(h,protected)
    }
    @Test fun `a merge leaves a disabled mod off whether it is matched by ID or by name`() = harness {h,_->
        h.base.resolve("mods/same-name.jar.disabled").writeBytes("unreadable".toByteArray())
        h.updates.preview(h.id,archive(h,"mods/old-disabled-2.0.jar" to SamplePack.jar("old_disabled",version="2"),"mods/same-name.jar" to SamplePack.jar("same_name"),"mods/other.jar" to SamplePack.jar("other")).inputStream());val ready=h.waitFor("READY")
        assertEquals(listOf("mods/old-disabled-2.0.jar","mods/same-name.jar"),ready.plan!!.heldBackMods)
        h.updates.apply(h.id,PackUpdateRequest(ready.token,"merge"));h.waitFor("COMPLETE")
        assertTrue("other.jar" in mods(h));listOf("old-disabled-2.0.jar","same-name.jar").forEach {assertFalse(it in mods(h),it)}
        assertContentEquals(SamplePack.jar("old_disabled"),h.base.resolve("mods/old-disabled.jar.disabled").readBytes());assertEquals("unreadable",h.base.resolve("mods/same-name.jar.disabled").readText())
    }
    @Test fun `an excluded client-only file does not replace the copy on the server`() = harness {h,_->
        h.base.resolve("mods/sodium-old.jar").writeBytes(SamplePack.jar("sodium",version="0.8.0"))
        h.updates.preview(h.id,pack(h).inputStream());val ready=h.waitFor("READY");assertEquals(listOf("mods/sodium-fabric-0.8.2+mc1.21.11.jar"),ready.plan!!.excludedClientMods)
        assertEquals("mods/sodium-old.jar",ready.plan.supersededMods.single {it.modId=="sodium"}.existing)
        h.updates.apply(h.id,PackUpdateRequest(ready.token,"merge"));h.waitFor("COMPLETE")
        assertTrue("sodium-old.jar" in mods(h));assertFalse("sodium-fabric-0.8.2+mc1.21.11.jar" in mods(h))
    }
    /** Fails the last write of the default pack, after files were removed, overwritten and added. */
    private val lastWrite="mods/lithium-fabric-0.21.0+mc1.21.11.jar"
    @Test fun `a completed rollback leaves the original files and only then lifts the start block`() = harness {h,protected->
        fun revision(file:Path)="${file.fileSize()}:${file.getLastModifiedTime().toMillis()}"
        val before=files(h).mapValues {(_,file)->file.readBytes() to revision(file)}
        h.updates.preview(h.id,pack(h).inputStream());val ready=h.waitFor("READY")
        h.intercept={if(it.op=="WRITE_COMMIT" && it.path==lastWrite)error("injected failure")}
        h.updates.apply(h.id,PackUpdateRequest(ready.token,"merge",overwriteConfig=true));val failed=h.waitFor("FAILED")
        assertEquals("RESTORED",failed.error!!.rollback);assertEquals(lastWrite,failed.error.file)
        val after=files(h);assertEquals(before.keys,after.keys);before.forEach {(path,original)->assertContentEquals(original.first,after.getValue(path).readBytes(),path)}
        // A runner revision is size and write time. Files the update never touched keep theirs; rewritten files are proven by content above.
        val rewritten=setOf("config/lithium.properties","mods/fabric-api-0.139.0+1.21.11.jar","mods/lithium-fabric-0.20.0+mc1.21.11.jar")
        (before.keys-rewritten).forEach {assertEquals(before.getValue(it).second,revision(after.getValue(it)),it)}
        assertFalse(marker(h).exists());assertFalse(h.manager.root.resolve("pack-updates").resolve(ready.token).listDirectoryEntries().any {it.name.startsWith(".restored-")})
        intact(h,protected)
    }
    @Test fun `a rollback that really fails keeps the start block and the originals`() = harness {h,_->
        h.updates.preview(h.id,pack(h).inputStream());val ready=h.waitFor("READY");var broken=false
        h.intercept={if(it.op=="WRITE_COMMIT" && it.path==lastWrite)broken=true;if(broken && it.op.startsWith("WRITE"))error("injected failure")}
        h.updates.apply(h.id,PackUpdateRequest(ready.token,"merge",overwriteConfig=true));val failed=h.waitFor("FAILED")
        assertEquals("FAILED",failed.error!!.rollback);assertEquals(setOf("config/lithium.properties","mods/fabric-api-0.139.0+1.21.11.jar","mods/lithium-fabric-0.20.0+mc1.21.11.jar"),failed.error.unrestored.toSet())
        assertEquals("pack-update:${ready.token}",marker(h).readText())
        val backup=h.manager.root.resolve(failed.backup!!);failed.error.unrestored.forEach {assertTrue(backup.resolve(it).exists(),it)}
        h.intercept={};h.acknowledgeRunnerEdits();assertEquals("INTERRUPTED_UPDATE",h.updates.blocker(h.id,"pu-test")!!.code)
        assertContains(assertFails {h.manager.start(h.id)}.message!!,"mrpack 업데이트 복구");assertEquals("STOPPED",h.manager.runtime(h.id).state)
        marker(h).deleteExisting()
    }
    @Test fun `an older runner handoff can neither start an update nor clear the edits of a newer one`() = harness {h,_->
        fun generation()="1767225600000000000-${java.util.UUID.randomUUID()}"
        fun ready(generation:String,revision:String)=h.manager.snapshotReady(h.id,"runner",SnapshotReady(generation,null,null,revision,editOnly=true))
        fun refused(token:String)=assertEquals("TRANSFER_ACTIVE",assertFailsWith<PackStepException>{h.updates.apply(h.id,PackUpdateRequest(token,"merge"))}.code)
        h.updates.preview(h.id,pack(h).inputStream());val first=h.waitFor("READY")
        edits(h).writeText("first");refused(first.token)
        val accepted=generation();ready(accepted,"first");refused(first.token) // announced, but its files have not arrived
        h.manager.snapshotCommitted(h.id,"runner",accepted);assertFalse(edits(h).exists())
        h.intercept={if(it.op=="WRITE_COMMIT" && it.path==lastWrite)error("injected failure")}
        h.updates.apply(h.id,PackUpdateRequest(first.token,"merge"));assertEquals("RESTORED",h.waitFor("FAILED").error!!.rollback);h.intercept={}
        // The rollback also changed runner files, so its own edits wait for a new copy. The earlier one no longer counts.
        val rolledBack=edits(h).readText();assertNotEquals("first",rolledBack)
        h.manager.snapshotCommitted(h.id,"runner",accepted);assertFails {ready(generation(),"first")};assertEquals(rolledBack,edits(h).readText())
        h.updates.preview(h.id,pack(h).inputStream());val second=h.waitFor("READY");assertEquals("TRANSFER_ACTIVE",second.plan!!.applyBlocker!!.code);refused(second.token)
        val current=generation();ready(current,rolledBack);h.manager.snapshotCommitted(h.id,"runner",current)
        h.updates.apply(h.id,PackUpdateRequest(second.token,"merge"));h.waitFor("COMPLETE")
        val updated=edits(h).readText();assertNotEquals(rolledBack,updated);assertFails {ready(generation(),rolledBack)};assertEquals(updated,edits(h).readText())
    }
    @Test fun `a file held by another program on Windows is explained as such in both languages`() {
        for(reason in listOf("The process cannot access the file because it is being used by another process","다른 프로세스가 파일을 사용 중이기 때문에 프로세스가 액세스 할 수 없습니다")) {
            val e=java.nio.file.FileSystemException("C:\\server\\mods\\a.jar",null,reason)
            // Seen on the runner itself, and as the text that the runner sent to the manager.
            for(seen in listOf(e,IllegalStateException(PackDiagnostics.describe(e))))assertEquals("PERMISSION_DENIED",PackDiagnostics.error(seen,"APPLY","pu-1").code)
        }
    }
    @Test fun `refused runner write restores changed files and reports the file reason and rollback`() = harness {h,protected->
        h.updates.preview(h.id,pack(h).inputStream());val ready=h.waitFor("READY")
        val before=h.base.resolve("mods").listDirectoryEntries().associate {it.name to it.readBytes()}
        val mods=h.base.resolve("mods")
        // Windows ignores a read-only folder. What refuses a write there is another program that holds the files open, such as the game.
        val held=if(System.getProperty("os.name").startsWith("Windows"))mods.listDirectoryEntries().filter {it.isRegularFile()}.map {java.io.RandomAccessFile(it.toFile(),"r")} else {mods.toFile().setWritable(false);emptyList()}
        val failed=try {h.updates.apply(h.id,PackUpdateRequest(ready.token,"replace",overwriteConfig=true));h.waitFor("FAILED")} finally {held.forEach {it.close()};mods.toFile().setWritable(true)}
        val error=failed.error!!
        assertEquals("PERMISSION_DENIED",error.code);assertEquals("APPLY",error.step);assertEquals("RESTORED",error.rollback);assertEquals(emptyList(),error.unrestored)
        assertTrue(error.file!!.startsWith("mods/"));assertFalse(error.detail.contains(temp.toString()),"no absolute runner path: ${error.detail}")
        assertTrue(error.correlationId.startsWith("pu-"));assertNotNull(error.hint)
        assertEquals("mixin.ai=true\n",h.base.resolve("config/lithium.properties").readText());assertFalse(h.base.resolve("config/newmod/settings.json").exists())
        assertEquals(before.keys,mods.listDirectoryEntries().map {it.name}.toSet());before.forEach {(n,b)->assertContentEquals(b,mods.resolve(n).readBytes())}
        assertFalse(h.manager.root.resolve(h.id).resolve("import.pending").exists(),"a fully restored failure must not block start or the next update")
        assertTrue(h.manager.runtime(h.id).events.any {"[${error.correlationId}]" in it.text && "PERMISSION_DENIED" in it.text})
        // After the permission is fixed (and the runner's restore edits are accepted) the same server updates normally.
        h.acknowledgeRunnerEdits();h.updates.preview(h.id,pack(h).inputStream());val retry=h.waitFor("READY");h.updates.apply(h.id,PackUpdateRequest(retry.token,"merge"));h.waitFor("COMPLETE")
        intact(h,protected)
    }
    @Test fun `stopped server waiting for file handoff is reported apart from a running server and keeps the preview`() = harness {h,_->
        h.updates.preview(h.id,pack(h).inputStream());val ready=h.waitFor("READY")
        for((state,code) in listOf("SYNC_FAILED" to "SYNC_FAILED","RUNNING" to "SERVER_RUNNING","UNKNOWN" to "RUNNER_STATE_UNKNOWN","SYNCING" to "TRANSFER_ACTIVE")) {
            h.manager.runtime(h.id).state=state
            val refused=assertFailsWith<PackStepException>{h.updates.apply(h.id,PackUpdateRequest(ready.token,"merge"))}
            assertEquals(code,refused.code,state);assertContains(refused.message!!,state)
            assertEquals("READY",h.updates.status(h.id)!!.phase);assertEquals(code,h.updates.status(h.id)!!.error!!.code)
        }
        h.manager.runtime(h.id).state="STOPPED";h.manager.root.resolve(h.id).resolve("runner-edits.pending").writeText("x")
        assertContains(assertFailsWith<PackStepException>{h.updates.apply(h.id,PackUpdateRequest(ready.token,"merge"))}.message!!,"runner-edits.pending")
        h.manager.root.resolve(h.id).resolve("runner-edits.pending").deleteExisting()
        h.updates.apply(h.id,PackUpdateRequest(ready.token,"merge"));assertNull(h.waitFor("COMPLETE").error)
    }
    @Test fun `different Minecraft pack is rejected intentionally with both versions and safe next steps`() = harness {h,protected->
        val refused=assertFailsWith<PackStepException>{h.updates.preview(h.id,SamplePack.archive("26.3","0.19.4",emptyList(),mapOf("overrides/mods/x.jar" to SamplePack.jar("x"))).inputStream())}
        assertEquals("VERSION_MISMATCH",refused.code)
        listOf("Fabric 0.19.3","Minecraft 1.21.11","Fabric 0.19.4","Minecraft 26.3").forEach {assertContains(refused.message!!,it)}
        val status=h.updates.status(h.id)!!;assertEquals("FAILED",status.phase);assertNull(status.plan);assertContains(status.error!!.hint!!,"월드 백업")
        assertFailsWith<PackStepException>{h.updates.preview(h.id,SamplePack.archive("1.21.10",SamplePack.LOADER,emptyList(),emptyMap()).inputStream())}.also {assertContains(h.updates.status(h.id)!!.error!!.hint!!,"다운그레이드")}
        intact(h,protected);assertEquals(SamplePack.MC,h.manager.instance(h.id).minecraft)
    }
    @Test fun `download failures name the file and reason without the private URL`() = harness {h,_->
        val good=SamplePack.jar("lithium");val url="https://cdn.modrinth.com/data/AbC/versions/1/lithium.jar?token=SECRET123&sig=abc"
        val bad=SamplePack.Download("mods/lithium.jar",good,url=url)
        h.importer.served[url]=SamplePack.jar("lithium",version="tampered")
        h.updates.preview(h.id,SamplePack.archive(downloads=listOf(bad),entries=emptyMap()).inputStream())
        val failed=h.waitFor("FAILED");val error=failed.error!!
        assertTrue(error.code in setOf("SIZE_MISMATCH","CHECKSUM_MISMATCH"),error.code);assertEquals("DOWNLOAD",error.step);assertContains(error.detail,"mods/lithium.jar");assertEquals("NOT_STARTED",error.rollback)
        assertFalse("SECRET123" in failed.toString())
        h.importer.served.remove(url);h.updates.preview(h.id,SamplePack.archive(downloads=listOf(bad),entries=emptyMap()).inputStream())
        h.waitFor("FAILED").error!!.let {assertEquals("DOWNLOAD_HTTP",it.code);assertContains(it.detail,"404")}
    }
    @Test fun `incomplete rollback keeps the start block and later reports the interrupted update`() {
        val base=temp.resolve("tx").createDirectories();val stage=temp.resolve("stage").createDirectories()
        listOf("mods/a.jar","mods/b.jar").forEach {base.resolve(it).also {p->p.parent.createDirectories();p.writeText("old")};stage.resolve(it).also {p->p.parent.createDirectories();p.writeText("new")}}
        var writes=0
        val ws=object:PackWorkspace {
            override fun list(path:String)=Files.list(base.resolve(path)).use {it.map {f->FileEntry(f.name,"$path/${f.name}",false,f.fileSize())}.toList()}
            override fun revision(path:String)=FileInventory.digest(base.resolve(path))
            override fun read(path:String,target:Path){Files.copy(base.resolve(path),target)}
            // a.jar is written, b.jar fails, and the restore of a.jar also fails: a genuine incomplete rollback.
            override fun write(path:String,source:Path){writes++;if(writes>=2)throw java.nio.file.AccessDeniedException(base.resolve(path).toString());source.copyTo(base.resolve(path),true)}
            override fun delete(path:String){base.resolve(path).deleteExisting()}
        }
        val expected=listOf("mods/a.jar","mods/b.jar").associateWith(ws::revision)
        val failure=assertFailsWith<PackRollbackFailed>{PackUpdateTransaction.apply(ws,stage,temp.resolve("backup"),expected,expected.keys,emptySet())}
        assertEquals("FAILED",failure.rollback);assertEquals(listOf("mods/a.jar"),failure.unrestored);assertEquals("mods/b.jar",failure.path)
        val error=PackDiagnostics.error(failure,"APPLY","pu-test",failure.rollback,failure.unrestored,failure.path)
        assertEquals("PERMISSION_DENIED",error.code);assertEquals("FAILED",error.rollback);assertFalse(error.detail.contains(temp.toString()))
        assertEquals("old",temp.resolve("backup/mods/a.jar").readText(),"the original stays available for manual recovery")
    }
    @Test fun `a restore that does not read back as the original counts as failed and older files are removed first`() {
        val base=temp.resolve("verify").createDirectories();val stage=temp.resolve("verify-stage").createDirectories()
        listOf(base to "mods/lib.jar",stage to "mods/Lib.jar",stage to "mods/z.jar").forEach {(root,path)->root.resolve(path).also {it.parent.createDirectories();it.writeText("${root.name} $path")}}
        val calls=mutableListOf<String>();var truncate=false;var fail=true
        val ws=object:PackWorkspace {
            override fun list(path:String)=Files.list(base.resolve(path)).use {it.map {f->FileEntry(f.name,"$path/${f.name}",false,f.fileSize())}.toList()}
            override fun revision(path:String)=FileInventory.digest(base.resolve(path))
            override fun read(path:String,target:Path){Files.copy(base.resolve(path),target)}
            override fun write(path:String,source:Path){calls+="write $path";if(fail && path=="mods/z.jar")error("injected failure");base.resolve(path).writeText(if(truncate && path=="mods/lib.jar")"cut" else source.readText())}
            override fun delete(path:String){calls+="delete $path";base.resolve(path).deleteExisting()}
        }
        val expected=mapOf("mods/lib.jar" to ws.revision("mods/lib.jar"));val writes=setOf("mods/Lib.jar","mods/z.jar")
        val restored=assertFailsWith<PackApplyFailed>{PackUpdateTransaction.apply(ws,stage,temp.resolve("verify-1/backup"),expected,writes,expected.keys)}
        assertEquals("RESTORED",restored.rollback);assertEquals(listOf("delete mods/lib.jar","write mods/Lib.jar","write mods/z.jar"),calls.take(3))
        assertEquals(listOf("mods/lib.jar"),ws.list("mods").map {it.path});assertEquals(expected.getValue("mods/lib.jar"),ws.revision("mods/lib.jar"),"content and revision are the original's")
        truncate=true
        assertEquals(listOf("mods/lib.jar"),assertFailsWith<PackRollbackFailed>{PackUpdateTransaction.apply(ws,stage,temp.resolve("verify-2/backup"),expected,writes,expected.keys)}.unrestored)
        truncate=false;fail=false;base.resolve("mods/lib.jar").writeText("verify mods/lib.jar")
        PackUpdateTransaction.apply(ws,stage,temp.resolve("verify-3/backup"),expected,writes,expected.keys)
        assertEquals(setOf("mods/Lib.jar","mods/z.jar"),ws.list("mods").map {it.path}.toSet())
    }
    @Test fun `interrupted update marker is reported precisely`() = harness {h,_->
        h.updates.preview(h.id,pack(h).inputStream());val ready=h.waitFor("READY")
        h.manager.root.resolve(h.id).resolve("import.pending").writeText("pack-update:${ready.token}")
        val refused=assertFailsWith<PackStepException>{h.updates.apply(h.id,PackUpdateRequest(ready.token,"merge"))}
        assertEquals("INTERRUPTED_UPDATE",refused.code);assertContains(refused.message!!,"pack-updates/${ready.token}/backup")
        h.manager.root.resolve(h.id).resolve("import.pending").deleteExisting()
    }
    @Test fun `sanitize removes credentials queries and absolute paths including nested causes`() {
        val cause=java.io.IOException("connect https://user:pw@files.example.com/private/a/b.jar?X-Amz-Signature=deadbeef&token=abc failed at /Users/someone/Library/servermanager/runner/mods/a.jar")
        val wrapped=IllegalStateException("mods/a.jar: Authorization: Bearer abcdefghijklmnop123 api_key=XYZ C:\\Users\\Sample\\servers\\Main\\mods\\a.jar",cause)
        val error=PackDiagnostics.error(wrapped,"DOWNLOAD","pu-x")
        listOf("user:pw","X-Amz","deadbeef","token=abc","abcdefghijklmnop123","XYZ","/Users/someone","Sample\\servers","C:\\").forEach {assertFalse(it in error.detail,"'$it' leaked: ${error.detail}")}
        assertContains(error.detail,"files.example.com");assertContains(error.detail,"mods/a.jar")
        assertTrue(PackDiagnostics.sanitize("x".repeat(5000)).length<=PackDiagnostics.MAX_DETAIL)
        assertEquals("a b",PackDiagnostics.sanitize("a\u0000\u001b b").replace("  "," "))
    }
}
