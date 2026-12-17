package com.aoo.bcg.redenvelope;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import java.net.InetSocketAddress;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.Executors;

/** Explicit, time-limited localhost test fixture. This class is not part of the shipped artifact. */
public final class RedEnvelopePracticeDemo {
    private RedEnvelopePracticeDemo() {}

    public static void main(String[] args) throws Exception {
        if (args.length < 1 || args.length > 2 || !"--local-practice".equals(args[0])) {
            throw new IllegalArgumentException("usage: --local-practice [seconds from 15 to 600]");
        }
        int seconds = args.length == 2 ? Integer.parseInt(args[1]) : 90;
        if (seconds < 15 || seconds > 600) throw new IllegalArgumentException("seconds must be from 15 to 600");

        var amber = new RedEnvelopePractice.Principal(910001, "练习岸灯", "practice-amber");
        var blue = new RedEnvelopePractice.Principal(910002, "练习白鹭", "practice-blue");
        var jade = new RedEnvelopePractice.Principal(910003, "练习月白", "practice-jade");
        // Disposable fixture credentials: random per run and unrelated to any account service.
        String amberToken = "practice-demo-" + UUID.randomUUID();
        String blueToken = "practice-demo-" + UUID.randomUUID();
        String jadeToken = "practice-demo-" + UUID.randomUUID();
        Map<String, RedEnvelopePractice.Principal> fixtures = Map.of(
            "Bearer " + amberToken, amber, "Bearer " + blueToken, blue, "Bearer " + jadeToken, jade);

        var game = new RedEnvelopePractice(Clock.systemUTC(), new SplittableRandom(20261211L));
        game.create(amber, "demo:seed:a", new RedEnvelopePractice.Create("casual-100", 5, 0, 3));
        game.create(blue, "demo:seed:b", new RedEnvelopePractice.Create("joy-680", 5, 6, 1));
        game.create(jade, "demo:seed:c", new RedEnvelopePractice.Create("joy-1000", 5, 7, 2));
        game.create(amber, "demo:seed:d", new RedEnvelopePractice.Create("joy-1200", 5, 8, 3));
        game.create(blue, "demo:seed:e", new RedEnvelopePractice.Create("advanced-2000", 5, 9, 1));

        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 32);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            server.setExecutor(executor);
            new RedEnvelopePracticeHttp(game, fixtures::get, new ObjectMapper()).mount(server, true);
            server.start();
            try {
                System.out.println("PRACTICE_URL=http://127.0.0.1:" + server.getAddress().getPort() + RedEnvelopePracticeHttp.BASE);
                System.out.println("PRACTICE_AMBER_TOKEN=" + amberToken);
                System.out.println("PRACTICE_BLUE_TOKEN=" + blueToken);
                System.out.println("PRACTICE_JADE_TOKEN=" + jadeToken);
                System.out.println("PRACTICE_AUTO_CLOSE_SECONDS=" + seconds);
                System.out.flush();
                Thread.sleep(Duration.ofSeconds(seconds));
            } finally {
                server.stop(0);
            }
        }
    }
}
