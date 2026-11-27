package com.aptos.ledger.config;

import com.aptos.ledger.domain.BusinessDayResolver;
import java.time.ZoneId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class LedgerConfig {

    @Bean
    public BusinessDayResolver businessDayResolver(@Value("${ledger.store-zone:UTC}") String zone) {
        return new BusinessDayResolver(ZoneId.of(zone));
    }
}
