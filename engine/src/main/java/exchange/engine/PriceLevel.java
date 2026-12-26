package exchange.engine;

/** Orders at one price, oldest first. A linked list, so cancelling from the middle is O(1). */
final class PriceLevel {
    final long price;
    Order first;
    Order last;
    long quantity;
    int orders;

    PriceLevel(long price) {
        this.price = price;
    }

    void append(Order order) {
        order.level = this;
        order.previous = last;
        if (last == null) {
            first = order;
        } else {
            last.next = order;
        }
        last = order;
        quantity += order.remaining;
        orders++;
    }

    void remove(Order order) {
        if (order.previous == null) {
            first = order.next;
        } else {
            order.previous.next = order.next;
        }
        if (order.next == null) {
            last = order.previous;
        } else {
            order.next.previous = order.previous;
        }
        order.previous = null;
        order.next = null;
        order.level = null;
        quantity -= order.remaining;
        orders--;
    }

    /** Reduces an order in place, which keeps its position in the queue. */
    void reduce(Order order, long by) {
        order.remaining -= by;
        quantity -= by;
    }

    boolean isEmpty() {
        return first == null;
    }
}
