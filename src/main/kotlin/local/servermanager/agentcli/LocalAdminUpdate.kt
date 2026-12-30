package local.servermanager

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE_NEW
import kotlin.io.path.*

/** Only a strictly newer, signed, fixed-name package can enter the normal supervisor queue. */
internal object LocalAdminUpdate {
    fun stage(desktop:DesktopLifecycle,dir:Path,version:String,current:String,key:ByteArray):UpdateDecision {
        require(SignedUpdates.compare(version,current)>0)
        val home=desktop.home
        val updates=home.resolve("updates")
        val pending=updates.resolve("pending.txt")
        val destination=updates.resolve(version)
        check(desktop.supervised && !desktop.stopping && !home.resolve("pending-data-location.txt").exists(NOFOLLOW_LINKS))
        check(!pending.exists(NOFOLLOW_LINKS) && !destination.exists(NOFOLLOW_LINKS))
        val failed=home.resolve("failed-update-version.txt")
        check(!failed.exists(NOFOLLOW_LINKS) || (!failed.isSymbolicLink() && failed.readText().trim()!=version))
        val source=dir.resolve("releases").resolve(version)
        listOf(dir,source.parent,source).forEach(LocalFiles::directory)
        fun input(name:String,max:Long):Path=source.resolve(name).also {
            LocalFiles.file(it)
            require(it.fileSize() in 1..max)
        }
        val manifest=input("update.properties",65536).readBytes()
        val signature=input("update.sig",1024).readBytes()
        val jarName="server-manager-$version.jar"
        val jar=input(jarName,150L*1024*1024)
        val verified=UpdatePackageVerifier.verify(manifest,signature,jar,key,version,current)
        require(verified is UpdatePackageVerifier.Result.Ok)
        check(home.toRealPath()==home && !updates.isSymbolicLink())
        updates.createDirectories()
        val temp=Files.createTempDirectory(updates,"local-")
        try {
            val copy=temp.resolve(jarName)
            Files.copy(jar,copy,NOFOLLOW_LINKS)
            LocalFiles.file(copy)
            require(UpdatePackageVerifier.verify(manifest,signature,copy,key,version,current)==verified)
            Files.write(temp.resolve("update.properties"),manifest,CREATE_NEW)
            Files.write(temp.resolve("update.sig"),signature,CREATE_NEW)
            val decision=desktop.updateDecision(verified.minHost,verified.maxHost)
            check(!desktop.stopping && !pending.exists(NOFOLLOW_LINKS) && !destination.exists(NOFOLLOW_LINKS))
            Files.move(temp,destination,ATOMIC_MOVE)
            UpdateRollback.stageConsent(home,version,current,false,false)
            atomicText(pending,version)
            desktop.updates.update(UpdateComponents.MANAGER_APP,current,version,"WAITING",
                waitReason=decision.waitReason ?: "APPLY_WHEN_SAFE")
            desktop.restartWhenIdle()
            return decision
        } finally {
            if(temp.exists(NOFOLLOW_LINKS)) {
                listOf(jarName,"update.properties","update.sig").forEach {temp.resolve(it).deleteIfExists()}
                temp.deleteIfExists()
            }
        }
    }
}
