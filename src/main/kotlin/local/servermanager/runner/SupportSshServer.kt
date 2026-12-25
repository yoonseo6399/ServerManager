package local.servermanager

import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.pubkey.UserAuthPublicKeyFactory
import org.apache.sshd.server.forward.RejectAllForwardingFilter
import org.apache.sshd.server.shell.ProcessShell
import org.apache.sshd.server.shell.InvertedShellWrapper
import org.apache.sshd.common.config.keys.PublicKeyEntry
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.core.CoreModuleProperties
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.time.Duration

data class SupportSshRequest(val publicKey:String,val minutes:Int=30)
data class SupportSshCommand(val sessionId:String,val publicKey:String,val validForMillis:Long,@get:com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT) val standing:Boolean=false,@get:com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) val consentId:String?=null)

/** An ephemeral SSH identity; never installs a system service or changes authorized_keys. */
class SupportSshServer(publicKey:String,@Volatile private var expiresAt:Long,home:Path):AutoCloseable {
    companion object {
        fun parseKey(text:String):PublicKey {
            require(text.length in 40..8192 && !text.contains('\n') && !text.contains('\r')) {"OpenSSH 공개키 한 줄을 입력하세요"}
            val entry=PublicKeyEntry.parsePublicKeyEntry(text)
            require(entry.keyType in setOf("ssh-ed25519","ssh-rsa","ecdsa-sha2-nistp256")) {"Ed25519, RSA 또는 ECDSA P-256 공개키를 사용하세요"}
            return entry.resolvePublicKey(null,emptyMap(),null).also {key->
                require(key !is java.security.interfaces.RSAPublicKey || key.modulus.bitLength()>=2048) {"RSA 공개키는 2048비트 이상이어야 합니다"}
            }
        }
    }
    private val allowed=parseKey(publicKey)
    private val hostKey=KeyPairGenerator.getInstance("RSA").apply {initialize(3072)}.generateKeyPair()
    private val server=SshServer.setUpDefaultServer()
    val hostPublicKey:String=PublicKeyEntry.toString(hostKey.public)
    val fingerprint:String=KeyUtils.getFingerPrint(hostKey.public)
    val port:Int get()=server.port
    init {
        require(expiresAt>System.currentTimeMillis() && expiresAt-System.currentTimeMillis()<=Duration.ofMinutes(30).toMillis())
        server.host="127.0.0.1";server.port=0
        server.keyPairProvider=KeyPairProvider.wrap(hostKey)
        server.userAuthFactories=listOf(UserAuthPublicKeyFactory.INSTANCE)
        server.setPublickeyAuthenticator {username,key,_->username=="support" && System.currentTimeMillis()<expiresAt && KeyUtils.compareKeys(allowed,key)}
        server.forwardingFilter=RejectAllForwardingFilter.INSTANCE
        CoreModuleProperties.AUTH_TIMEOUT.set(server,Duration.ofSeconds(30))
        CoreModuleProperties.IDLE_TIMEOUT.set(server,Duration.ofMinutes(30))
        CoreModuleProperties.MAX_CONCURRENT_SESSIONS.set(server,1)
        // SSH is deliberately an OS-user shell, not a filesystem sandbox. The UI explains this grant.
        val windows=System.getProperty("os.name").startsWith("Windows")
        val shell=if(windows)listOf("powershell.exe","-NoLogo","-NoProfile","-NoExit") else listOf("/bin/sh","-i")
        server.setShellFactory {InvertedShellWrapper(ProcessShell(shell))}
        server.setCommandFactory {channel,command->
            val args=if(windows)listOf("powershell.exe","-NoLogo","-NoProfile","-NonInteractive","-Command",command) else listOf("/bin/sh","-c",command)
            InvertedShellWrapper(ProcessShell(args))
        }
        server.properties["support.runner.home"]=home.toAbsolutePath().toString()
        server.start()
    }
    fun renew(validForMillis:Long){
        require(validForMillis in 1..Duration.ofMinutes(30).toMillis());check(System.currentTimeMillis()<expiresAt)
        expiresAt=System.currentTimeMillis()+validForMillis
    }
    override fun close(){server.stop(true)}
}
