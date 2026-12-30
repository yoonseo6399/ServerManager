import java.io.*;
import java.net.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Properties;

/** Stands in for a Minecraft server: same start and stop lines, port, commands, world lock and saving. A numbered line every 50 ms makes gaps visible. */
public class StandInGame {
    private static final DateTimeFormatter CLOCK=DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final Path WORLD=Path.of("world");
    private static long tick=0;
    private static boolean saved=false;

    private static synchronized void say(String text) {System.out.println("["+LocalTime.now().format(CLOCK)+"] [Server thread/INFO]: "+text);}
    private static synchronized boolean step() {if(saved)return false;tick++;say("tick "+tick);return true;}
    private static synchronized void save() {
        if(saved)return;
        saved=true;say("Stopping the server");say("Saving worlds");
        try {Files.writeString(WORLD.resolve("level.dat"),Long.toString(tick));} catch(IOException e) {say("Could not save: "+e);}
        say("ThreadedAnvilChunkStorage: All dimensions are saved");System.out.flush();
    }
    public static void main(String[] args) throws Exception {
        Properties settings=new Properties();
        try(InputStream in=Files.newInputStream(Path.of("server.properties"))) {settings.load(in);}
        Files.createDirectories(WORLD);
        FileChannel lock=FileChannel.open(WORLD.resolve("session.lock"),StandardOpenOption.CREATE,StandardOpenOption.WRITE);
        if(lock.tryLock()==null)throw new IllegalStateException("The world is already in use");
        Runtime.getRuntime().addShutdownHook(new Thread(StandInGame::save));
        ServerSocket players=new ServerSocket();
        players.bind(new InetSocketAddress(settings.getProperty("server-ip","127.0.0.1"),Integer.parseInt(settings.getProperty("server-port"))));
        say("Starting minecraft server version 1.21.1");
        daemon(()->{while(true){Socket player=players.accept();daemon(()->play(player));}});
        daemon(()->{
            // Like the real server, the game goes on when nobody can type commands any more.
            BufferedReader in=new BufferedReader(new InputStreamReader(System.in));
            for(String line;(line=in.readLine())!=null;) {if(line.trim().equals("stop"))System.exit(0);say("Command: "+line);}
        });
        say("Done (0.100s)! For help, type \"help\"");
        while(step())Thread.sleep(50);
        Thread.sleep(60000);
    }
    /** Answers the first bytes of a player and then sends the present tick again and again. */
    private static void play(Socket player) throws Exception {
        try(player) {
            if(player.getInputStream().read()<0)return;
            while(true) {player.getOutputStream().write(("tick "+tick+"\n").getBytes());Thread.sleep(100);}
        }
    }
    private interface Work {void run() throws Exception;}
    private static void daemon(Work work) {
        Thread thread=new Thread(()->{try {work.run();} catch(Exception ended) {}});
        thread.setDaemon(true);thread.start();
    }
}
