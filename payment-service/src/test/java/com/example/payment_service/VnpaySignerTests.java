package com.example.payment_service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.example.payment_service.client.vnpay.VnpaySigner;

import tools.jackson.databind.json.JsonMapper;

class VnpaySignerTests {
    private static final String SECRET = "TESTSECRETKEY0123456789ABCDEF0123456789";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void signsAndVerifiesQueryParamsAndRejectsTampering() {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("vnp_TxnRef", "a1b2c3d4");
        params.put("vnp_Amount", "15000000");
        params.put("vnp_OrderInfo", "Thanh toan phien 123");
        params.put("vnp_TmnCode", "DEMOV210");
        params.put("vnp_ResponseCode", "00");

        String signedQuery = VnpaySigner.buildSignedQuery(params, SECRET);
        assertThat(signedQuery).contains("vnp_Amount=15000000&vnp_OrderInfo=Thanh+toan+phien+123");
        assertThat(signedQuery).contains("&vnp_SecureHash=");

        Map<String, String> parsed = VnpaySigner.parseRawQueryParams(signedQuery);
        assertThat(VnpaySigner.verifyQueryParams(parsed, SECRET)).isTrue();
        assertThat(VnpaySigner.verifyQueryParams(parsed, SECRET + "X")).isFalse();

        Map<String, String> tampered = new LinkedHashMap<>(parsed);
        tampered.put("vnp_Amount", "15000100");
        assertThat(VnpaySigner.verifyQueryParams(tampered, SECRET)).isFalse();

        Map<String, String> missingHash = new LinkedHashMap<>(parsed);
        missingHash.remove("vnp_SecureHash");
        assertThat(VnpaySigner.verifyQueryParams(missingHash, SECRET)).isFalse();
    }

    @Test
    void verifiesBoth15FieldAnd13FieldQueryDrResponseSignatures() throws Exception {
        String hash15 = VnpaySigner.signPipe(SECRET,
                "resp1", "querydr", "00", "Success", "DEMOV210", "txn1", "5000000",
                "NCB", "20261223101500", "14000001", "01", "00", "Truy van", "", "");
        var node15 = JSON.readTree("""
                {
                  "vnp_ResponseId": "resp1", "vnp_Command": "querydr", "vnp_ResponseCode": "00",
                  "vnp_Message": "Success", "vnp_TmnCode": "DEMOV210", "vnp_TxnRef": "txn1",
                  "vnp_Amount": "5000000", "vnp_BankCode": "NCB", "vnp_PayDate": "20261223101500",
                  "vnp_TransactionNo": "14000001", "vnp_TransactionType": "01",
                  "vnp_TransactionStatus": "00", "vnp_OrderInfo": "Truy van",
                  "vnp_PromotionCode": "", "vnp_PromotionAmount": "",
                  "vnp_SecureHash": "%s"
                }
                """.formatted(hash15));
        assertThat(VnpaySigner.verifyQueryDrResponse(node15, SECRET)).isTrue();
        assertThat(VnpaySigner.verifyQueryDrResponse(node15, "WRONG")).isFalse();

        String hash13 = VnpaySigner.signPipe(SECRET,
                "resp2", "querydr", "00", "Success", "DEMOV210", "txn1", "5000000",
                "NCB", "20261223101500", "14000001", "01", "00", "Truy van");
        var node13 = JSON.readTree("""
                {
                  "vnp_ResponseId": "resp2", "vnp_Command": "querydr", "vnp_ResponseCode": "00",
                  "vnp_Message": "Success", "vnp_TmnCode": "DEMOV210", "vnp_TxnRef": "txn1",
                  "vnp_Amount": "5000000", "vnp_BankCode": "NCB", "vnp_PayDate": "20261223101500",
                  "vnp_TransactionNo": "14000001", "vnp_TransactionType": "01",
                  "vnp_TransactionStatus": "00", "vnp_OrderInfo": "Truy van",
                  "vnp_SecureHash": "%s"
                }
                """.formatted(hash13));
        assertThat(VnpaySigner.verifyQueryDrResponse(node13, SECRET)).isTrue();
    }

    @Test
    void verifiesRefundResponsePipeSignature() throws Exception {
        String hash = VnpaySigner.signPipe(SECRET,
                "rf-resp-1", "refund", "00", "Refund Success", "DEMOV210", "txn1",
                "2000000", "14009999", "03", "05", "Hoan tien");
        var node = JSON.readTree("""
                {
                  "vnp_ResponseId": "rf-resp-1", "vnp_Command": "refund", "vnp_ResponseCode": "00",
                  "vnp_Message": "Refund Success", "vnp_TmnCode": "DEMOV210", "vnp_TxnRef": "txn1",
                  "vnp_Amount": "2000000", "vnp_TransactionNo": "14009999",
                  "vnp_TransactionType": "03", "vnp_TransactionStatus": "05",
                  "vnp_OrderInfo": "Hoan tien", "vnp_SecureHash": "%s"
                }
                """.formatted(hash));
        assertThat(VnpaySigner.verifyRefundResponse(node, SECRET)).isTrue();
        assertThat(VnpaySigner.verifyRefundResponse(node, "WRONG")).isFalse();
    }
}
