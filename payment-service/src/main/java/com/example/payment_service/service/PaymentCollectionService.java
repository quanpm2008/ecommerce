package com.example.payment_service.service;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.payment_service.client.GatewayStatus;
import com.example.payment_service.client.OrderCheckoutPayableClient;
import com.example.payment_service.client.OrderCheckoutPayableClient.Payable;
import com.example.payment_service.client.PaymentGateway;
import com.example.payment_service.client.ProviderContracts.CreatePaymentRequest;
import com.example.payment_service.client.ProviderContracts.CreatePaymentResponse;
import com.example.payment_service.client.ProviderContracts.PaymentProviderContext;
import com.example.payment_service.client.ProviderContracts.PaymentQueryRequest;
import com.example.payment_service.client.ProviderContracts.PaymentQueryResponse;
import com.example.payment_service.client.ProviderHttpGateway.ProviderHttpException;
import com.example.payment_service.client.ProviderHttpGateway.UncertainResultException;
import com.example.payment_service.entity.Payment;
import com.example.payment_service.entity.PaymentStatus;
import com.example.payment_service.repository.PaymentCollectionWorkRepository;
import com.example.payment_service.repository.PaymentRepository;
import com.fasterxml.jackson.annotation.JsonUnwrapped;

import feign.FeignException;

@Service
public class PaymentCollectionService {
    private static final Logger logger = LoggerFactory.getLogger(PaymentCollectionService.class);
    private static final int[] DEFAULT_RETRY_SECONDS = {5, 15, 30, 60};
    private static final ZoneId VIETNAM_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter VNPAY_DATE = DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(VIETNAM_ZONE);

    private final PaymentRepository payments;
    private final PaymentCollectionWorkRepository work;
    private final PaymentOutcomeService outcomes;
    private final OrderCheckoutPayableClient order;
    private final ObjectProvider<PaymentGateway> gateway;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final String orderCredential;
    private final String environment;
    private final Duration leaseLength;

    public PaymentCollectionService(PaymentRepository payments, PaymentCollectionWorkRepository work,
            PaymentOutcomeService outcomes,
            OrderCheckoutPayableClient order, ObjectProvider<PaymentGateway> gateway,
            PlatformTransactionManager transactionManager, Clock clock,
            @Value("${payment.order.credential:}") String orderCredential,
            @Value("${payment.provider.environment:DEV}") String environment,
            @Value("${payment.provider.timeout:2s}") Duration providerTimeout) {
        this.payments = payments;
        this.work = work;
        this.outcomes = outcomes;
        this.order = order;
        this.gateway = gateway;
        this.transactions = new TransactionTemplate(transactionManager);
        this.clock = clock;
        this.orderCredential = orderCredential;
        this.environment = environment;
        this.leaseLength = providerTimeout.multipliedBy(4).plusSeconds(2);
    }

    public boolean isActiveGatewaySimulated() {
        var active = gateway.getIfAvailable();
        return active == null || active.isSimulated();
    }

    public CollectionView createOrGet(UUID checkoutId) {
        if (work.closedAt(checkoutId) != null) {
            var existing = payments.findByCheckoutSessionId(checkoutId);
            if (existing.isEmpty()) {
                return null;
            }
            verifySnapshot(existing.orElseThrow(), fetchPayable(checkoutId));
            return creationView(checkoutId, true);
        }
        PaymentGateway activeGateway = gateway.getIfAvailable();
        if (activeGateway == null) {
            throw new SourceUnavailable();
        }
        Payable checkout = fetchPayable(checkoutId);
        boolean newlyCreated = Boolean.TRUE.equals(transactions.execute(transaction -> {
            var guard = work.lockCheckout(checkoutId);
            var existing = payments.findByCheckoutSessionId(checkoutId);
            if (existing.isPresent()) {
                verifySnapshot(existing.orElseThrow(), checkout);
                return false;
            }
            Instant now = clock.instant();
            if (guard.isClosed() || !"AWAITING_PAYMENT".equals(checkout.status())
                    || !checkout.expiresAt().isAfter(now)) {
                return false;
            }
            String providerName = activeGateway.providerName();
            var payment = new Payment(checkoutId, checkout.customerId(), checkout.totalAmountVnd(),
                    "VND", providerName, environment, checkoutId.toString());
            payment.setExpiresAt(checkout.expiresAt());
            payments.saveAndFlush(payment);
            if (PaymentGateway.VNPAY.equals(providerName)) {
                payment.setProviderOrderRef(payment.getPaymentId().toString().replace("-", ""));
                payment.setProviderCreateDate(VNPAY_DATE.format(now));
                payments.saveAndFlush(payment);
            }
            work.schedule(payment.getPaymentId(), now);
            return true;
        }));
        if (newlyCreated) {
            process(checkoutId);
        }
        return creationView(checkoutId,
                !"AWAITING_PAYMENT".equals(checkout.status()) || !checkout.expiresAt().isAfter(clock.instant()));
    }

    public CollectionView read(UUID checkoutId) {
        var result = readWithOwner(checkoutId);
        return result == null ? null : result.collection();
    }

    public CheckoutCollectionView readWithOwner(UUID checkoutId) {
        return view(checkoutId, false);
    }

    public List<UUID> dueCheckouts() {
        return work.dueCheckouts(clock.instant(), gateway.getIfAvailable() != null);
    }

    public void process(UUID checkoutId) {
        PaymentGateway provider = gateway.getIfAvailable();
        Dispatch dispatch = transactions.execute(transaction -> claim(checkoutId, provider));
        if (dispatch == null) {
            return;
        }
        CreatePaymentResponse created = null;
        PaymentQueryResponse queried = null;
        try {
            if (!dispatch.query()) {
                created = provider.createPayment(dispatch.request(), dispatch.providerContext());
            } else {
                queried = provider.queryPayment(dispatch.queryRequest());
            }
        } catch (ProviderHttpException upstream) {
            if (dispatch.query() && upstream.statusCode() == 404 && dispatch.providerRef() == null
                    && dispatch.paymentUrl() == null && canResumeInitialSend(dispatch)) {
                created = resumeInitialSend(provider, dispatch.request(), dispatch.providerContext());
            } else {
                logger.warn("Payment provider HTTP error for checkout {} (query={}): status={}",
                        checkoutId, dispatch.query(), upstream.statusCode());
            }
        } catch (UncertainResultException upstream) {
            // The durable intent stays pending until a matching provider result is observed.
            logger.warn("Payment provider call uncertain for checkout {} (query={}): {}",
                    checkoutId, dispatch.query(), upstream.getMessage());
        }
        var createResult = created;
        var queryResult = queried;
        int[] retrySchedule = provider == null ? DEFAULT_RETRY_SECONDS : provider.pollBackoffSeconds();
        transactions.executeWithoutResult(transaction -> finish(dispatch, createResult, queryResult, retrySchedule));
    }

    private Dispatch claim(UUID checkoutId, PaymentGateway provider) {
        var guard = work.lockCheckout(checkoutId);
        Payment payment = payments.findByCheckoutSessionId(checkoutId).orElse(null);
        if (payment == null) {
            return null;
        }
        UUID paymentId = payment.getPaymentId();
        Instant now = clock.instant();
        var storedObservation = work.unappliedObservation(paymentId, payment.getExpiresAt());
        if (storedObservation != null) {
            outcomes.applyObservation(payment, guard.isClosed(), storedObservation, now);
            return null;
        }
        if (provider == null || !provider.providerName().equals(payment.getProvider())
                || guard.isClosed() || !payment.isPending()) {
            return null;
        }
        var scheduled = work.find(paymentId).orElse(null);
        if (scheduled == null || !scheduled.isDue(now)) {
            return null;
        }
        if (!scheduled.dispatchStarted() && !payment.getExpiresAt().isAfter(now)) {
            work.stop(paymentId);
            return null;
        }
        UUID lease = UUID.randomUUID();
        work.claim(paymentId, lease, now.plus(leaseLength));
        var createRequest = new CreatePaymentRequest(paymentId, checkoutId, payment.getAmountVnd(),
                payment.getCurrency(), payment.getExpiresAt());
        var providerContext = new PaymentProviderContext(payment.getProviderOrderRef(),
                payment.getProviderCreateDate(), null);
        var queryRequest = new PaymentQueryRequest(paymentId, payment.getProviderOrderRef(),
                payment.getProviderCreateDate(), payment.getExpiresAt(), payment.getAmountVnd(), payment.getCurrency());
        return new Dispatch(createRequest, providerContext, queryRequest, lease, scheduled.dispatchStarted(),
                scheduled.queryAttempts(), payment.getProviderTransactionId(), payment.getPaymentUrl());
    }

    private boolean canResumeInitialSend(Dispatch dispatch) {
        return Boolean.TRUE.equals(transactions.execute(transaction -> {
            var guard = work.lockCheckout(dispatch.request().checkoutSessionId());
            return !guard.isClosed() && dispatch.request().expiresAt().isAfter(clock.instant())
                    && work.find(dispatch.request().paymentId())
                            .map(job -> dispatch.lease().equals(job.leaseId())).orElse(false);
        }));
    }

    private static CreatePaymentResponse resumeInitialSend(PaymentGateway provider, CreatePaymentRequest request,
            PaymentProviderContext context) {
        try {
            return provider.createPayment(request, context);
        } catch (UncertainResultException | ProviderHttpException upstream) {
            return null;
        }
    }

    private void finish(Dispatch dispatch, CreatePaymentResponse created, PaymentQueryResponse queried,
            int[] retrySeconds) {
        var guard = work.lockCheckout(dispatch.request().checkoutSessionId());
        UUID paymentId = dispatch.request().paymentId();
        var current = work.find(paymentId).orElseThrow();
        if (guard.isClosed()) {
            // A query dispatched before close can still confirm an already captured payment.
            // This records the result without scheduling further collection work or restoring the link.
            if (queried != null && queried.status() == GatewayStatus.SUCCESS) {
                Payment payment = payments.findByIdForUpdate(paymentId).orElseThrow();
                if (payment.isPending() && matches(payment, queried, true)) {
                    Instant now = clock.instant();
                    work.observe(paymentId, queried, now);
                    outcomes.applyObservation(payment, true, queried, now);
                }
            }
            return;
        }
        if (!dispatch.lease().equals(current.leaseId())) {
            return;
        }
        Payment payment = payments.findByIdForUpdate(paymentId).orElseThrow();
        Instant now = clock.instant();
        if (!payment.isPending()) {
            work.stop(paymentId);
            return;
        }
        if (applyObservation(payment, created, queried, now)) {
            return;
        }
        int[] schedule = (retrySeconds == null || retrySeconds.length == 0) ? DEFAULT_RETRY_SECONDS : retrySeconds;
        int attempt = dispatch.query() ? Math.min(dispatch.queryAttempts() + 1, schedule.length - 1) : 0;
        work.retry(paymentId, dispatch.lease(), attempt, now.plusSeconds(schedule[attempt]));
    }

    private boolean applyObservation(Payment payment,
            CreatePaymentResponse created, PaymentQueryResponse queried, Instant now) {
        if (queried != null && matches(payment, queried, false)) {
            if (queried.status() != GatewayStatus.PENDING) {
                work.observe(payment.getPaymentId(), queried, now);
                outcomes.applyObservation(payment, false, queried, now);
                return true;
            }
            updateLink(payment, queried.providerTransactionId(), queried.paymentUrl(), now);
        } else if (created != null && matchesCreateRef(payment, created.providerTransactionId())) {
            updateLink(payment, created.providerTransactionId(),
                    created.status() == GatewayStatus.PENDING ? created.paymentUrl() : null, now);
        }
        return false;
    }

    private static boolean matches(Payment payment, PaymentQueryResponse queried, boolean closed) {
        boolean vnpay = PaymentGateway.VNPAY.equals(payment.getProvider());
        boolean refOk = switch (queried.status()) {
            case PENDING -> vnpay ? matchesOptionalRef(payment, queried.providerTransactionId())
                    : matchesRef(payment, queried.providerTransactionId());
            case FAILED -> vnpay ? matchesOptionalRef(payment, queried.providerTransactionId())
                    : matchesRef(payment, queried.providerTransactionId());
            case SUCCESS -> matchesRef(payment, queried.providerTransactionId());
        };
        if (!refOk || payment.getAmountVnd() != queried.amountVnd() || !"VND".equals(queried.currency())) {
            return false;
        }
        if (!vnpay && !payment.getExpiresAt().equals(queried.expiresAt())) {
            return false;
        }
        if (queried.errorCode() != null && queried.errorCode().length() > 100) {
            return false;
        }
        if (queried.status() == GatewayStatus.SUCCESS) {
            if (queried.completedAt() == null) {
                return false;
            }
            if (!vnpay && !queried.completedAt().isBefore(payment.getExpiresAt())) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesCreateRef(Payment payment, String ref) {
        if (PaymentGateway.VNPAY.equals(payment.getProvider())) {
            return matchesOptionalRef(payment, ref);
        }
        return matchesRef(payment, ref);
    }

    private static boolean matchesOptionalRef(Payment payment, String ref) {
        if (ref == null || ref.isBlank()) {
            return true;
        }
        return matchesRef(payment, ref);
    }

    private static boolean matchesRef(Payment payment, String ref) {
        return ref != null && !ref.isBlank() && ref.length() <= 255
                && (payment.getProviderTransactionId() == null || payment.getProviderTransactionId().equals(ref));
    }

    private static void updateLink(Payment payment, String ref, String url, Instant now) {
        if (ref != null && !ref.isBlank()) {
            payment.setProviderTransactionId(ref);
        }
        if (payment.getExpiresAt().isAfter(now) && usableLink(url) && payment.getPaymentUrl() == null) {
            payment.setPaymentUrl(url);
        }
    }

    private static boolean usableLink(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        try {
            var uri = URI.create(url);
            return uri.getHost() != null && uri.getUserInfo() == null
                    && ("https".equalsIgnoreCase(uri.getScheme())
                        || ("http".equalsIgnoreCase(uri.getScheme()) && ("127.0.0.1".equals(uri.getHost())
                            || "localhost".equalsIgnoreCase(uri.getHost()) || "[::1]".equals(uri.getHost()))));
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    private CollectionView creationView(UUID checkoutId, boolean hideLink) {
        var snapshot = view(checkoutId, hideLink);
        return snapshot == null ? null : snapshot.collection();
    }

    private CheckoutCollectionView view(UUID checkoutId, boolean hideLink) {
        return transactions.execute(transaction -> {
            var payment = payments.findByCheckoutSessionId(checkoutId).orElse(null);
            if (payment == null) {
                return null;
            }
            Instant closedAt = work.closedAt(checkoutId);
            String url = !hideLink && closedAt == null && payment.isPending() && payment.getExpiresAt() != null
                    && payment.getExpiresAt().isAfter(clock.instant()) ? payment.getPaymentUrl() : null;
            var collection = new CollectionView(payment.getPaymentId(), payment.getCheckoutSessionId(), payment.getStatus(), url,
                    payment.getExpiresAt(), closedAt, payment.getAmountVnd(), payment.getCurrency(),
                    payment.getProviderTransactionId(), payment.getErrorCode(), payment.getCompletedAt(),
                    isSimulated(payment));
            return new CheckoutCollectionView(payment.getCustomerId(), collection);
        });
    }

    private boolean isSimulated(Payment payment) {
        var active = gateway.getIfAvailable();
        if (active != null && active.providerName().equals(payment.getProvider())) {
            return active.isSimulated();
        }
        return true;
    }

    private Payable fetchPayable(UUID checkoutId) {
        if (orderCredential.isBlank()) {
            throw new SourceUnavailable();
        }
        try {
            var envelope = order.payable(checkoutId, orderCredential);
            var payable = envelope == null ? null : envelope.data();
            if (payable == null || payable.customerId() == null || payable.expiresAt() == null
                    || payable.status() == null || payable.totalAmountVnd() == null || payable.totalAmountVnd() <= 0
                    || payable.orders() == null || payable.orders().isEmpty()
                    || payable.orders().stream().anyMatch(row -> row == null || row.orderId() == null)) {
                throw new SourceUnavailable();
            }
            return payable;
        } catch (FeignException upstream) {
            if (upstream.status() == 404) {
                throw new CheckoutNotFound();
            }
            throw new SourceUnavailable();
        }
    }

    private static void verifySnapshot(Payment payment, Payable checkout) {
        if (!payment.getCustomerId().equals(checkout.customerId())
                || !payment.getAmountVnd().equals(checkout.totalAmountVnd())
                || !checkout.expiresAt().equals(payment.getExpiresAt())) {
            throw new CheckoutConflict();
        }
    }

    private record Dispatch(CreatePaymentRequest request, PaymentProviderContext providerContext,
            PaymentQueryRequest queryRequest, UUID lease, boolean query,
            int queryAttempts, String providerRef, String paymentUrl) { }

    public record CollectionView(UUID paymentId, UUID checkoutSessionId, PaymentStatus status, String paymentUrl,
            Instant expiresAt, Instant collectionClosedAt, long amountVnd, String currency,
            String providerTransactionId, String errorCode, Instant completedAt, boolean isSimulated) { }

    public record CheckoutCollectionView(UUID customerId, @JsonUnwrapped CollectionView collection) { }

    public static final class SourceUnavailable extends RuntimeException { }
    public static final class CheckoutNotFound extends RuntimeException { }
    public static final class CheckoutConflict extends RuntimeException { }
}
