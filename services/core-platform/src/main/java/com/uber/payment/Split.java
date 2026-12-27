package com.uber.payment;

/**
 * Who gets how much of what a rider pays, in the smallest unit of the currency.
 *
 * <p>Tax and platform fee are rounded, and the driver gets what is left. So the three
 * parts are always exactly the whole; three rounded percentages are often one paisa
 * more or less, and the ledger would refuse the trip. Whole numbers only: with
 * {@code double}, 0.2 x 24,500 is already not 4,900 in every order of the steps.
 */
record Split(long tax, long platformFee, long driverShare) {

    static Split of(long amount, int taxPercent, int platformFeePercent) {
        long tax = rounded(amount * taxPercent, 100 + taxPercent);   // it is inside the price: 5 of 105, not 5 of 100
        long net = amount - tax;
        long fee = rounded(net * platformFeePercent, 100);
        return new Split(tax, fee, net - fee);
    }

    long amount() {
        return tax + platformFee + driverShare;
    }

    /**
     * The same proportions for a refund. Each part is the difference of "refunded so far" after and
     * before, so many small refunds take back exactly what one large one would, and never more than
     * there was. The fee is a share of what is left after the tax: with both cut from the whole, a
     * refund of one paisa could take one from each, and the driver would have to get one.
     */
    Split ofRefund(long before, long refund) {
        Split was = refunded(before);
        Split is = refunded(before + refund);
        return new Split(is.tax - was.tax, is.platformFee - was.platformFee, is.driverShare - was.driverShare);
    }

    private Split refunded(long total) {
        long taxBack = Math.multiplyExact(tax, total) / amount();
        long netBack = total - taxBack;
        long feeBack = Math.multiplyExact(platformFee, netBack) / (platformFee + driverShare);
        return new Split(taxBack, feeBack, netBack - feeBack);
    }

    private static long rounded(long value, long divisor) {
        return (value + divisor / 2) / divisor;
    }
}
