package com.kronoledger;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class KronoLedgerApplication {
    public static void main(String[] args) {
        SpringApplication.run(KronoLedgerApplication.class, args);
    }
}
