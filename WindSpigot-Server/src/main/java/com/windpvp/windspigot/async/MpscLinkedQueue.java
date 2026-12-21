package com.windpvp.windspigot.async;

import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;

/**
 * Multi-producer single-consumer linked queue (Vyukov). {@link #offer} is
 * wait-free: one atomic swap and one store, so a producer never waits for
 * another. Array-based MPSC queues make every producer spin while one of them
 * resizes, and on a loaded machine with more busy threads than cores that
 * producer can be preempted for a whole time slice.
 *
 * {@link #poll} must only be called by one thread at a time. It returns null
 * when the queue is empty, and also when a producer has swapped the tail but
 * not linked its node yet; {@link #isEmpty} still reports false then, so the
 * caller can try again later.
 */
public final class MpscLinkedQueue<E> {

	private static final class Node<E> {
		E value;
		volatile Node<E> next;

		Node(E value) {
			this.value = value;
		}
	}

	@SuppressWarnings("rawtypes")
	private static final AtomicReferenceFieldUpdater<MpscLinkedQueue, Node> TAIL = AtomicReferenceFieldUpdater
			.newUpdater(MpscLinkedQueue.class, Node.class, "tail");

	private Node<E> head; // consumer only; a stub whose value is already taken
	private volatile Node<E> tail;

	public MpscLinkedQueue() {
		Node<E> stub = new Node<>(null);
		this.head = stub;
		this.tail = stub;
	}

	@SuppressWarnings("unchecked")
	public void offer(E value) {
		Node<E> node = new Node<>(value);
		Node<E> prev = (Node<E>) TAIL.getAndSet(this, node);
		prev.next = node;
	}

	public E poll() {
		Node<E> next = this.head.next;
		if (next == null) {
			return null;
		}
		E value = next.value;
		next.value = null;
		this.head = next;
		return value;
	}

	/** True if nothing has been offered since the last poll that emptied it. */
	public boolean isEmpty() {
		return this.tail == this.head;
	}

	/** Consumer only: drops everything currently linked. */
	public void clear() {
		while (this.poll() != null) {
		}
	}
}
