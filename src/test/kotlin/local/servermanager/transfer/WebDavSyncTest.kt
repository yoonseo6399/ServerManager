package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.*
import java.nio.file.Files
import java.nio.file.Path
import java.net.InetSocketAddress
import kotlin.io.path.*
import kotlin.test.*

class WebDavSyncTest {
    @TempDir lateinit var temp:Path
    @Test fun `WebDAV password stays encrypted and file manifest changes only for changed files`() {
        val manager=mock(ServerManager::class.java)
        `when`(manager.root).thenReturn(temp)
            `when`(manager.runtime("instance")).thenReturn(RuntimeState())
            `when`(manager.instance("instance")).thenReturn(Instance("instance","test",loaderVersion="21.1.249",port=25565,memoryMb=512,javaPath="java"))
        `when`(manager.onSignal(any<(ServerSignal)->Unit>() ?: {})).thenReturn(AutoCloseable {})
        val settings=WebDavSettings(manager)
        val password="private-app-password-for-test"
        settings.save(WebDavSave(WebDavConfig(true,"https://cloud.example.test/remote.php/dav/files/me/ServerManager","me"),0,password))
        assertTrue(settings.view().passwordConfigured)
        assertEquals(password,WebDavSettings(manager).credentials()?.second)
        assertFalse(temp.resolve("security/webdav/settings.json").readText().contains(password))
        val sync=WebDavSync(manager,settings)
        try {
            val server=temp.resolve("server").also { it.createDirectories() }
            server.resolve("world").createDirectories()
            server.resolve("world/level.dat").writeText("first")
            server.resolve("mods").createDirectories()
            server.resolve("mods/a.jar").writeText("same")
            val (before,dirs)=sync.collect(server)
            assertEquals(setOf("mods","world"),dirs)
            server.resolve("world/level.dat").writeText("second")
            val (after,_)=sync.collect(server)
            assertEquals(setOf("world/level.dat"),after.filter { (path,file)->before[path]!=file }.keys)
            server.resolve("mods/a.jar").deleteIfExists()
            val (deleted,_)=sync.collect(server)
            assertEquals(setOf("mods/a.jar"),before.keys-deleted.keys)
            Files.createSymbolicLink(server.resolve("outside"),temp)
            assertFailsWith<IllegalArgumentException> { sync.collect(server) }
        } finally { sync.close() }
    }

    @Test fun `a restart is not copied to the cloud while the final stop is`() {
        val manager=mock(ServerManager::class.java);val runtime=RuntimeState().apply {state="STOPPED"}
        `when`(manager.root).thenReturn(temp);`when`(manager.runtime("instance")).thenReturn(runtime)
        `when`(manager.instance("instance")).thenReturn(Instance("instance","test",loaderVersion="21.1.249",port=25565,memoryMb=512,javaPath="java"))
        lateinit var signal:(ServerSignal)->Unit
        doAnswer {@Suppress("UNCHECKED_CAST") (it.arguments[0] as (ServerSignal)->Unit).also {listener->signal=listener};AutoCloseable {}}.`when`(manager).onSignal(any<(ServerSignal)->Unit>() ?: {})
        val settings=WebDavSettings(manager);settings.save(WebDavSave(WebDavConfig(true,"https://127.0.0.1:1/dav","me"),0,"password"))
        val sync=WebDavSync(manager,settings)
        try {
            signal(ServerSignal("instance","stop","",exit=ServerExit(0,true,"RESTART")));assertFalse(sync.status("instance").inProgress,"copying now would refuse the start that follows")
            signal(ServerSignal("instance","stop","",exit=ServerExit(0,true,"MANUAL")))
            assertTrue(sync.status("instance").let {it.inProgress || it.lastError!=null},"the final stop is still copied")
        } finally {sync.close()}
    }

    @Test fun `a request during a copy is carried out after it`() {
        val objects=java.util.concurrent.ConcurrentHashMap<String,ByteArray>();val manifests=java.util.concurrent.atomic.AtomicInteger()
        val uploading=java.util.concurrent.CountDownLatch(1);val release=java.util.concurrent.CountDownLatch(1);var state="STOPPED"
        val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/") { exchange ->
            val path=exchange.requestURI.path;val old=objects[path];val put=exchange.requestMethod=="PUT"
            if(put) {
                val body=exchange.requestBody.readAllBytes()
                if(path.endsWith("/manifest.json"))manifests.incrementAndGet() else if(uploading.count>0) {uploading.countDown();release.await(20,java.util.concurrent.TimeUnit.SECONDS)}
                objects[path]=body
            }
            if(path.endsWith("/manifest.json"))exchange.responseHeaders.add("ETag","\"${manifests.get()}\"")
            val code=if(exchange.requestMethod=="MKCOL" || put)201 else if(old==null)404 else 200
            val body=if(exchange.requestMethod=="GET" && code==200)old!! else byteArrayOf()
            exchange.sendResponseHeaders(code,if(body.isEmpty())-1 else body.size.toLong());if(body.isNotEmpty())exchange.responseBody.write(body)
            exchange.close()
        }
        server.start()
        val manager=mock(ServerManager::class.java);val settings=mock(WebDavSettings::class.java)
        val config=WebDavConfig(true,"http://127.0.0.1:${server.address.port}/dav","user")
        `when`(manager.root).thenReturn(temp);`when`(manager.runtime("instance")).thenReturn(RuntimeState())
        `when`(manager.instance("instance")).thenReturn(Instance("instance","test",loaderVersion="21.1.249",port=25565,memoryMb=512,javaPath="java"))
        `when`(manager.serverDir("instance")).thenReturn(temp.resolve("server"));`when`(manager.view("instance")).thenAnswer {mapOf("state" to state)}
        `when`(manager.onSignal(any<(ServerSignal)->Unit>() ?: {})).thenReturn(AutoCloseable {})
        `when`(settings.view()).thenReturn(WebDavView(config,1,true));`when`(settings.credentials()).thenReturn(config to "test-password")
        temp.resolve("instance").createDirectories();val world=temp.resolve("server").also {it.createDirectories()}.resolve("world.dat")
        fun waitFor(done:()->Boolean) {val end=System.nanoTime()+20_000_000_000;while(!done()) {check(System.nanoTime()<end) {"did not happen in time"};Thread.sleep(20)}}
        val sync=WebDavSync(manager,settings)
        try {
            world.writeText("first");sync.schedule("instance")
            assertTrue(uploading.await(20,java.util.concurrent.TimeUnit.SECONDS))
            world.writeText("the final stop");sync.schedule("instance");release.countDown()
            waitFor {!sync.status("instance").inProgress && manifests.get()>=1}
            val saved=jacksonObjectMapper().readTree(objects.getValue("/dav/instances/instance/manifest.json"))
            assertEquals(FileInventory.digest(world),saved.path("files").path("world.dat").path("sha256").asText(),"the cloud must hold the last stop")
            assertNull(sync.status("instance").lastError)
        } finally {sync.close();server.stop(0)}
    }

    @Test fun `sync uploads only changed blobs and rejects remote generation conflicts`() {
        val objects=mutableMapOf<String,ByteArray>()
        val etags=mutableMapOf<String,String>()
        val writes=mutableMapOf<String,Int>()
        val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/") { exchange ->
            val path=exchange.requestURI.path
            val old=objects[path]
            val code=when(exchange.requestMethod) {
                "MKCOL" -> 201
                "HEAD","GET" -> if(old==null)404 else 200
                "PUT" -> {
                    val match=exchange.requestHeaders.getFirst("If-Match")
                    val absent=exchange.requestHeaders.getFirst("If-None-Match")
                    if((match!=null && match!=etags[path]) || (absent=="*" && old!=null))412 else {
                        objects[path]=exchange.requestBody.readAllBytes()
                        writes[path]=(writes[path] ?: 0)+1
                        etags[path]="\"${writes[path]}\""
                        if(old==null)201 else 204
                    }
                }
                else -> 405
            }
            etags[path]?.let { exchange.responseHeaders.add("ETag",it) }
            val body=if(exchange.requestMethod=="GET" && code==200) old!! else byteArrayOf()
            exchange.sendResponseHeaders(code,if(exchange.requestMethod=="HEAD" || code==204) -1 else body.size.toLong())
            if(body.isNotEmpty())exchange.responseBody.write(body)
            exchange.close()
        }
        server.start()
        try {
            val manager=mock(ServerManager::class.java)
            val settings=mock(WebDavSettings::class.java)
            `when`(manager.root).thenReturn(temp)
            `when`(manager.runtime("instance")).thenReturn(RuntimeState())
            `when`(manager.instance("instance")).thenReturn(Instance("instance","test",loaderVersion="21.1.249",port=25565,memoryMb=512,javaPath="java"))
            `when`(manager.serverDir("instance")).thenReturn(temp.resolve("server"))
            `when`(manager.view("instance")).thenReturn(mapOf("state" to "STOPPED"))
            `when`(manager.onSignal(any<(ServerSignal)->Unit>() ?: {})).thenReturn(AutoCloseable {})
            `when`(settings.credentials()).thenReturn(WebDavConfig(true,"http://127.0.0.1:${server.address.port}/dav","user") to "test-password")
            temp.resolve("instance").createDirectories()
            val base=temp.resolve("server").also { it.createDirectories() }
            base.resolve("world.dat").writeText("first")
            val sync=WebDavSync(manager,settings)
            try {
                val first=sync.syncNow("instance")
                val blobPrefix="/dav/instances/instance/objects/"
                assertEquals(1,writes.keys.count { it.startsWith(blobPrefix) })
                assertEquals(1,writes["/dav/instances/instance/manifest.json"])
                assertEquals(first.generation,sync.syncNow("instance").generation)
                assertEquals(1,writes["/dav/instances/instance/manifest.json"])
                base.resolve("world.dat").writeText("second")
                val second=sync.syncNow("instance")
                assertNotEquals(first.generation,second.generation)
                assertEquals(2,writes.keys.count { it.startsWith(blobPrefix) })
                assertEquals(2,writes["/dav/instances/instance/manifest.json"])
                val path="/dav/instances/instance/manifest.json"
                objects[path]=jacksonObjectMapper().writeValueAsBytes(second.copy(generation="someone-else"))
                etags[path]="\"external\""
                base.resolve("world.dat").writeText("third")
                assertFailsWith<IllegalStateException> { sync.syncNow("instance") }
                assertEquals("third",base.resolve("world.dat").readText())
                assertEquals(2,writes.keys.count { it.startsWith(blobPrefix) })
            } finally { sync.close() }
        } finally { server.stop(0) }
    }
}
