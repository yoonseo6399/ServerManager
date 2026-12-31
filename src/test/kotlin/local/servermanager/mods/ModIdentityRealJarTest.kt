package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Path
import java.util.zip.ZipFile
import kotlin.io.path.*
import kotlin.test.*

/** Compares the range reader with the JDK's own ZIP reader on real mod JARs. Read only; runs only when SM_REAL_MOD_JARS names a folder of JARs. */
@EnabledIfEnvironmentVariable(named="SM_REAL_MOD_JARS",matches=".+")
class ModIdentityRealJarTest {
    private fun declared(jar:Path):Set<String> = ZipFile(jar.toFile()).use {zip->
        fun text(name:String)=zip.getEntry(name)?.let {entry->zip.getInputStream(entry).use {it.readBytes().decodeToString()}}
        val json=jacksonObjectMapper();val ids=mutableSetOf<String>()
        text("fabric.mod.json")?.let {ids+=json.readTree(it).path("id").asText()}
        text("quilt.mod.json")?.let {ids+=json.readTree(it).path("quilt_loader").path("id").asText()}
        for(name in listOf("META-INF/neoforge.mods.toml","META-INF/mods.toml"))text(name)?.let {org.tomlj.Toml.parse(it).getArray("mods")}?.let {mods->(0 until mods.size()).forEach {ids+=mods.getTable(it).getString("modId").orEmpty()}}
        ids
    }
    @Test fun `an identified JAR declares exactly the IDs the JDK reads`() {
        val jars=Path.of(System.getenv("SM_REAL_MOD_JARS")).listDirectoryEntries("*.jar").sorted();assertTrue(jars.isNotEmpty(),"no JAR in the folder")
        // An unidentified file is always kept by an update, so it is counted but is not a failure.
        val (known,unknown)=jars.map {it to ModIdentity.local(it)}.partition {it.second.known}
        known.forEach {(jar,identity)->assertEquals(declared(jar),identity.ids,jar.name)}
        println("identified ${known.size}, unidentified ${unknown.size}: ${unknown.joinToString {it.first.name}}")
        assertTrue(known.isNotEmpty(),"not one JAR was identified")
    }
}
