package top.keiskei.superagent.example;

import top.keiskei.superagent.sdk.spring.EnableSuperAgent;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
@EnableSuperAgent
public class SuperAgentExampleApplication {
    public static void main(String[] args) {
        SpringApplication.run(SuperAgentExampleApplication.class, args);
    }
}
