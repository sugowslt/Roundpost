package com.sugowslt.roundpost

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.scheduling.annotation.EnableScheduling

@SpringBootApplication
@EnableScheduling
class RoundpostApplication

fun main(args: Array<String>) {
    runApplication<RoundpostApplication>(*args)
}
