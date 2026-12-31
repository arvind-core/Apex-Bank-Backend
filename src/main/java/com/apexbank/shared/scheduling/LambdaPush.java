package com.apexbank.shared.scheduling;

import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.InvocationType;

public final class LambdaPush {
    private static final String REGION = "[a-z]{2}(?:-[a-z0-9]+)+-[0-9]+";

    private LambdaPush() {}

    public static String requireAlias(String arn) {
        if (!arn.matches("arn:aws:lambda:" + REGION
                + ":[0-9]{12}:function:[A-Za-z0-9_-]{1,64}:(?![0-9]+$)[A-Za-z0-9_-]{1,128}")) {
            throw new IllegalStateException("A qualified Lambda alias ARN is required");
        }
        return arn;
    }

    public static void invoke(LambdaClient client, String aliasArn, String payload) {
        // A timeout can occur after AWS accepts the event. The durable receipt
        // or revision owns the retry, including when the SDK cannot confirm it.
        var response = client.invoke(request -> request.functionName(aliasArn)
                .invocationType(InvocationType.EVENT).payload(SdkBytes.fromUtf8String(payload))
                .overrideConfiguration(config -> config.apiCallTimeout(java.time.Duration.ofSeconds(2))
                        .apiCallAttemptTimeout(java.time.Duration.ofSeconds(1))));
        if (!Integer.valueOf(202).equals(response.statusCode()) || response.functionError() != null) {
            throw new IllegalStateException("Unconfirmed asynchronous invocation");
        }
    }
}
