package example;

import java.util.List;
import redis.clients.jedis.JedisPooled;

public class SlidingWindowDemo {
    public static void main(String[] args) throws InterruptedException {
        String host = System.getenv().getOrDefault("REDIS_HOST", "localhost");
        int port = Integer.parseInt(System.getenv().getOrDefault("REDIS_PORT", "6379"));
        try (JedisPooled redis = new JedisPooled(host, port)) {
            for (int i = 1; i <= 60; i++) {
                @SuppressWarnings("unchecked")
                List<Long> result = (List<Long>) redis.fcall("sliding_window",
                        List.of("rate_limit:{demo-user}"), List.of("10000", "5"));
                System.out.printf("request=%d allowed=%s current=%d previous=%d previousWeight=%.3f%n",
                        i, result.get(0) == 1, result.get(1), result.get(2), result.get(3) / 1000.0);
                Thread.sleep(500);
            }
        }
    }
}
