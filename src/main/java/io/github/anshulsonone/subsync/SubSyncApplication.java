package io.github.anshulsonone.subsync;

import io.github.anshulsonone.subsync.engine.PurchaseGuard;
import io.github.anshulsonone.subsync.engine.RevenueCatEventHandler;
import io.github.anshulsonone.subsync.engine.SchedulerLock;
import io.github.anshulsonone.subsync.engine.StripeEventHandler;
import io.github.anshulsonone.subsync.engine.StripeSignatureVerifier;
import io.github.anshulsonone.subsync.store.InMemoryEntitlementStore;
import io.github.anshulsonone.subsync.web.DeliveryLog;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

import java.time.Clock;
import java.util.Set;

@SpringBootApplication
public class SubSyncApplication {

    public static void main(String[] args) {
        SpringApplication.run(SubSyncApplication.class, args);
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    InMemoryEntitlementStore entitlementStore() {
        return new InMemoryEntitlementStore(Set.of("u-ana", "u-ben"));
    }

    @Bean
    StripeSignatureVerifier stripeSignatureVerifier(@Value("${stripe.webhook-secret}") String secret, Clock clock) {
        return new StripeSignatureVerifier(secret, StripeSignatureVerifier.DEFAULT_TOLERANCE_SECONDS, clock);
    }

    @Bean
    StripeEventHandler stripeEventHandler(InMemoryEntitlementStore store, Clock clock) {
        return new StripeEventHandler(store, clock);
    }

    @Bean
    RevenueCatEventHandler revenueCatEventHandler(InMemoryEntitlementStore store,
                                                  @Value("${revenuecat.accept-sandbox:false}") boolean acceptSandbox,
                                                  Clock clock) {
        return new RevenueCatEventHandler(store, acceptSandbox, clock);
    }

    @Bean
    PurchaseGuard purchaseGuard(InMemoryEntitlementStore store, Clock clock) {
        return new PurchaseGuard(store, clock);
    }

    @Bean
    SchedulerLock schedulerLock() {
        return new SchedulerLock();
    }

    @Bean
    DeliveryLog deliveryLog() {
        return new DeliveryLog();
    }
}
