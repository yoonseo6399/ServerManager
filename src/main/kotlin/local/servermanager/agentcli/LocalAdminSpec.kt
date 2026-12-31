package local.servermanager

/** A refusal the caller can act on. [code] is stable for scripts; [exit] becomes the exit code of `sm-agent local`. */
internal class LocalAdminError(val code:String,override val message:String,val exit:Int=AgentCli.INVALID,val data:Any?=null):Exception(message)

/** [value] null means a flag without a value. */
internal data class LocalOption(val name:String,val value:String?,val required:Boolean,val help:String)
internal data class LocalCommand(val name:String,val tier:String,val summary:String,val options:List<LocalOption>,val waits:Boolean=false) {
    val usage get()="sm-agent local $name"+options.joinToString("") {o->
        val text="--${o.name}"+(o.value?.let {" $it"} ?: "")
        if(o.required)" $text" else " [$text]"
    }+(if(waits)" [--${LocalCommands.WAIT} SECONDS]" else "")
}

/** The one description of `sm-agent local`: help output, client-side checks and flag parsing all come from here. */
internal object LocalCommands {
    private fun need(name:String,value:String,help:String)=LocalOption(name,value,true,help)
    private fun may(name:String,value:String,help:String)=LocalOption(name,value,false,help)
    private fun flag(name:String,help:String)=LocalOption(name,null,false,help)
    private val owner=need("owner","ID@EPOCH","`local owners`의 owner 값")
    private val instance=need("id","SERVER","서버 ID")
    private val runner=need("runner","RUNNER","실행기 ID")
    private val eula=flag("accept-eula","Minecraft EULA(https://aka.ms/MinecraftEULA)에 동의. 실제 실행에 필수")
    private val plan=flag("plan","검사 결과만 보고 아무것도 만들지 않음")
    private val memory=may("memory","MIB","최대 메모리. 기본 2048")
    private val port=may("port","PORT","내부 게임 포트 1024~65535. 생략하면 빈 포트를 고름")
    private val java=may("java","MAJOR","`local capacity`가 보여 주는 Java 중 하나. 경로는 받지 않음")
    private val sha=may("sha256","HEX","`local stage`가 출력한 값. 실제 실행에 필수")
    private val expiry=listOf(may("ttl","MINUTES","5~1440. 기본 60"),flag("no-expiry","만료 없음에 동의"))
    private fun command(name:String,tier:String,summary:String,vararg options:LocalOption,waits:Boolean=false)=
        LocalCommand(name,tier,summary,listOf(owner)+options,waits)

    val all=listOf(
        LocalCommand("owners","read","사용할 소유자 고르기",emptyList()),
        command("status","read","관리 앱 버전, 재시작·업데이트 상태"),
        command("capacity","read","메모리·디스크 여유, 고를 수 있는 Java, 생성 한도"),
        command("versions","read","Minecraft 버전, --minecraft를 주면 로더 버전",need("loader","LOADER",Launchers.types.joinToString("|")),may("minecraft","VERSION","로더 버전을 볼 Minecraft 버전")),
        command("instances","read","서버 목록"),
        command("instance","read","서버 하나",instance),
        command("logs","read","서버 콘솔 로그(비밀값·주소는 가림, 입력한 명령은 뺌)",instance,may("limit","N","1~500. 기본 100"),may("after","NO","이 번호 다음부터")),
        command("runners","read","실행기 목록"),
        command("runner","read","실행기 하나의 허용·배정 서버, 중계, 지원 SSH 상태",runner),
        command("audit","read","최근 감사 기록",may("limit","N","1~300. 기본 50")),
        command("system-logs","read","관리 앱의 현재 실행 로그(민감한 줄은 숨김)",may("after","SEQ","이 번호 다음부터"),may("limit","N","1~500. 기본 100"),may("level","LEVEL","ALL|INFO|WARN|ERROR")),
        command("transfer-alerts","read","멈춘 파일 인계 경고"),
        command("credentials","read","내가 발급한 에이전트 토큰"),
        command("guilds","read","연결된 Discord 서버"),
        command("channels","read","Discord 채널",need("guild","ID","Discord 서버 ID")),
        command("member","read","Discord 구성원 확인",need("guild","ID","Discord 서버 ID"),need("id","ID","구성원 ID")),
        command("jobs","read","생성·가져오기·설치 작업 목록"),
        command("job","read","작업 하나",need("id","JOB","작업 ID"),may("log","N","서버 이벤트 마지막 N줄, 1~200"),waits=true),

        command("revoke","reduce","에이전트 토큰 하나 폐기",need("id","CREDENTIAL","자격 증명 ID")),
        command("revoke-all","reduce","모든 소유자의 에이전트 토큰 폐기",need("confirm","yes","확인")),
        command("runner-disallow","reduce","실행기의 서버 허용 해제. 배정된 서버는 종료된 뒤에만",runner,instance),
        command("runner-revoke","reduce","실행기 등록 폐기. 되돌릴 수 없고 배정된 서버가 없어야 함",runner,need("confirm","NAME","실행기 이름")),
        command("relay-cut","reduce","이 실행기의 직접 중계 즉시 차단",runner),
        command("ssh-close","reduce","열린 임시 지원 SSH 닫기",runner),
        command("ssh-revoke","reduce","상시 지원 SSH 허용 철회",runner),

        command("start","operate","서버 시작",instance),
        command("stop","operate","서버 정상 종료",instance),
        command("restart","operate","서버 재시작",instance),
        command("edit","operate","이름·메모리·포트 변경",instance,may("name","NAME","1~80자"),memory.copy(help="최대 메모리(MiB)"),port.copy(help="내부 게임 포트")),
        command("assign","operate","이미 허용된 실행기에 배정, none이면 해제",instance,need("runner","RUNNER|none","실행기 ID")),
        command("manager-restart","operate","관리 앱 재시작"),
        command("manager-update","operate","서명된 새 버전 예약",need("version","VERSION","releases 폴더에 둔 버전")),

        command("create","create","빈 서버 만들기",need("name","NAME","1~80자, 기존 서버와 달라야 함"),need("loader","LOADER",Launchers.types.joinToString("|")),
            need("minecraft","VERSION","1.18 이상 정식 버전"),need("loader-version","VERSION","`local versions`의 값. Vanilla는 Minecraft 버전과 같음"),
            port,memory,java,flag("install","만든 뒤 공식 서버 파일까지 설치"),plan,eula,waits=true),
        command("install","create","아직 설치하지 않은 서버에 공식 서버 파일 설치",instance,waits=true),
        command("import-archive","create","대기 폴더의 서버 ZIP으로 새 서버 만들기",need("file","NAME.zip","`local stage`에 넣은 파일 이름"),may("name","NAME","생략하면 ZIP에서 인식한 이름"),
            may("loader","LOADER","생략하면 ZIP에서 인식한 값"),may("minecraft","VERSION","위와 같음"),may("loader-version","VERSION","위와 같음"),may("jar","NAME.jar","실행할 서버 JAR. Forge·NeoForge는 쓰지 않음"),
            port,memory,may("java","MAJOR","이 서버에 필요한 Java 버전"),flag("install","실행 파일이 없으면 공식 파일 설치"),sha,plan,eula,waits=true),
        command("import-pack","create","대기 폴더의 mrpack으로 새 서버를 만들고 설치",need("file","NAME.mrpack","`local stage`에 넣은 파일 이름"),may("name","NAME","생략하면 팩 이름"),
            port,memory,java,flag("include-client-mods","클라이언트 전용 모드도 넣기"),sha,plan,eula,waits=true),
        command("job-cancel","create","설치기 실행 전의 작업 취소. 만들던 서버는 보관 폴더로 이동",need("id","JOB","작업 ID")),
        command("job-discard","create","실패하거나 설치되지 않은, 이 작업이 만든 서버를 보관 폴더로 이동",need("id","JOB","작업 ID"),need("confirm","NAME","서버 이름")),

        command("issue-diagnostic","issue","진단용 토큰 발급",need("name","NAME","토큰 이름"),need("scopes","SCOPE,…","instances:read,logs:read,runners:read"),may("instances","ID,…","허용 서버"),may("runners","ID,…","허용 실행기"),need("out","NAME.token","새 파일 이름"),*expiry.toTypedArray()),
        command("issue-discord","issue","Discord 채널 토큰 발급",need("name","NAME","토큰 이름"),need("guild","ID","Discord 서버 ID"),need("grants","CHANNEL:ACCESS[:THREADS],…","허용 채널"),need("out","NAME.token","새 파일 이름"),
            may("peer","ID","상대"),may("kind","user|bot","상대 종류"),may("consent","yes","상대 동의 확인"),*expiry.toTypedArray()),
        command("issue-dm","issue","Discord DM 토큰 발급",need("name","NAME","토큰 이름"),need("guild","ID","Discord 서버 ID"),need("recipient","ID","상대"),need("kind","user|bot","상대 종류"),need("scopes","dm-send,dm-read","허용 범위"),
            may("consent","yes","상대 동의 확인. 필수"),need("out","NAME.token","새 파일 이름"),*expiry.toTypedArray()),

        LocalCommand("stage","client","파일을 비공개 대기 폴더로 복사하고 SHA-256 출력. 관리 앱에 연결하지 않음",listOf(
            may("from","PATH","복사할 .zip 또는 .mrpack"),may("as","NAME","대기 폴더에서 쓸 이름(영문·숫자·._-)"),may("remove","NAME","대기 파일 삭제"),flag("list","대기 파일 목록"))),
        LocalCommand("help","client","명령 목록, `help COMMAND`는 옵션 설명",emptyList()))
    private val byName=all.associateBy {it.name}
    val flags=all.flatMap {it.options}.filter {it.value==null}.map {it.name}.toSet()
    fun find(name:String)=byName[name]

    const val WAIT="wait"
    val exits=linkedMapOf("0" to "성공. --wait이면 작업까지 성공","2" to "명령·옵션이 잘못됨. 관리 앱에 보내지 않음","4" to "권한이 없거나 허용되지 않음","5" to "대상을 찾을 수 없음",
        "6" to "요청·계획 검사·작업이 실패했거나 지금은 할 수 없는 상태","7" to "관리 앱이나 필요한 외부 목록에 연결할 수 없음","9" to "--wait 시간이 지났지만 작업은 계속 진행 중","1" to "그 밖의 오류")
    private val tiers=linkedMapOf("read" to "조회","reduce" to "차단·권한 줄이기","operate" to "운영","create" to "새 서버 만들기","issue" to "토큰 발급","client" to "관리 앱에 연결하지 않음")
    fun help(name:String?):Any {
        if(name==null)return linkedMapOf("usage" to "sm-agent local COMMAND [--option value …]","tiers" to tiers,
            "commands" to all.map {linkedMapOf("name" to it.name,"tier" to it.tier,"summary" to it.summary,"usage" to it.usage)},
            "exitCodes" to exits,"environment" to mapOf(LocalFiles.ENV to "관리 앱과 같은 비공개 폴더의 절대 경로"),"guide" to "docs/LOCAL_ADMIN.md")
        val command=find(name) ?: throw unknown(name)
        val options=command.options.map {linkedMapOf("name" to "--${it.name}","value" to it.value,"required" to it.required,"help" to it.help)}+
            if(command.waits)listOf(linkedMapOf("name" to "--$WAIT","value" to "SECONDS","required" to false,"help" to "작업이 끝날 때까지 최대 1~7200초 기다림")) else emptyList()
        return linkedMapOf("name" to command.name,"tier" to command.tier,"summary" to command.summary,"usage" to command.usage,"options" to options)
    }
    private fun unknown(name:String)=LocalAdminError("usage","알 수 없는 명령입니다: ${name.take(60)}. `sm-agent local help`를 보세요",AgentCli.USAGE)
    /** Catches typing mistakes before anything is sent. The manager checks every request again on its own. */
    fun check(args:List<String>) {
        val command=find(args.first()) ?: throw unknown(args.first())
        fun wrong(text:String):Nothing=throw LocalAdminError("usage","$text. `sm-agent local help ${command.name}`을 보세요",AgentCli.USAGE)
        val known=command.options.associateBy {it.name}
        val seen=mutableSetOf<String>()
        var n=1
        while(n<args.size) {
            val name=args[n++]
            val option=if(command.waits && name=="--$WAIT")LocalOption(WAIT,"SECONDS",false,"") else known[name.removePrefix("--").takeIf {name.startsWith("--")}] ?: wrong("${name.take(60)} 은(는) ${command.name}에서 쓸 수 없습니다")
            if(!seen.add(option.name))wrong("--${option.name} 을(를) 두 번 지정했습니다")
            if(option.value!=null) {
                val value=args.getOrNull(n++)
                if(value.isNullOrBlank() || value.startsWith("--"))wrong("--${option.name} 값이 필요합니다")
            }
        }
        command.options.firstOrNull {it.required && it.name !in seen}?.let {wrong("--${it.name} 이(가) 필요합니다")}
    }
}
