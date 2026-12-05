package io.seatengine.service;

import io.seatengine.config.ReservationProperties;
import io.seatengine.domain.Booking;
import io.seatengine.domain.ErrorCode;
import io.seatengine.domain.Event;
import io.seatengine.domain.EventStatus;
import io.seatengine.domain.Hold;
import io.seatengine.domain.ReservationException;
import io.seatengine.domain.VenueLayout;
import io.seatengine.persistence.BookingRepository;
import io.seatengine.persistence.EventRepository;
import io.seatengine.persistence.EventSeatRepository;
import io.seatengine.persistence.HoldRepository;
import io.seatengine.strategy.SeatHoldStrategies;
import io.seatengine.strategy.SeatHoldStrategy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The public demo event: created once, found again after restarts, and reset to "everything
 * free" on demand and every {@code reservation.demo.reset-interval}.
 *
 * <p><b>Several instances starting at once</b> must not create two demo events. "Look it up,
 * create it if missing" is check-then-act, the same race as the naive hold strategy, and there is
 * no row to lock yet. So the whole step runs under a Postgres advisory lock on a fixed name: the
 * second instance waits, then finds the event the first one created.
 *
 * <p><b>The reset can't deadlock with normal traffic</b>, because it takes locks in the order
 * every other operation uses: hold rows first (confirm, release and the sweeper also lock the
 * hold before its seats), then booking rows (as cancel does), then seat rows sorted by seat id.
 */
@Service
public class DemoService {

	static final String SEED_LOCK = "seat-engine:demo-seed";
	/** Rows A-C ("Front") and D-H ("Back"), 15 seats each: 120 seats. */
	static final VenueLayout DEMO_LAYOUT = new VenueLayout(List.of(
			new VenueLayout.Section("Front", rows("A", "B", "C")),
			new VenueLayout.Section("Back", rows("D", "E", "F", "G", "H"))));
	private static final Map<String, Integer> DEMO_PRICES = Map.of("Front", 4500, "Back", 2500);
	private static final int SEATS_PER_ROW = 15;

	private static final Logger log = LoggerFactory.getLogger(DemoService.class);

	private final ReservationProperties.Demo settings;
	private final EventRepository events;
	private final EventSeatRepository eventSeats;
	private final HoldRepository holds;
	private final BookingRepository bookings;
	private final VenueService venueService;
	private final EventService eventService;
	private final SeatHoldStrategies strategies;
	private final SeatMapCache seatMapCache;
	private final SeatChangePublisher seatChanges;
	private final TransactionTemplate tx;
	private final AtomicReference<UUID> demoEventId = new AtomicReference<>();

	public DemoService(ReservationProperties properties, EventRepository events, EventSeatRepository eventSeats,
			HoldRepository holds, BookingRepository bookings, VenueService venueService, EventService eventService,
			SeatHoldStrategies strategies, SeatMapCache seatMapCache, SeatChangePublisher seatChanges,
			TransactionTemplate tx) {
		this.settings = properties.demo();
		this.events = events;
		this.eventSeats = eventSeats;
		this.holds = holds;
		this.bookings = bookings;
		this.venueService = venueService;
		this.eventService = eventService;
		this.strategies = strategies;
		this.seatMapCache = seatMapCache;
		this.seatChanges = seatChanges;
		this.tx = tx;
	}

	/** What a reset changed. */
	public record ResetResult(UUID eventId, int holdsReleased, int bookingsCancelled, int seatsFreed) {
	}

	/**
	 * Creates the demo venue and event unless an event with the demo name already exists, and
	 * remembers its id. Safe to call from several instances at once (advisory lock).
	 *
	 * @return the demo event's id
	 */
	public UUID ensureDemoEvent() {
		UUID id = tx.execute(status -> {
			events.lockNameForTransaction(SEED_LOCK);
			return events.findByName(settings.eventName()).map(Event::id).orElseGet(this::createDemoEvent);
		});
		demoEventId.set(id);
		return id;
	}

	/**
	 * The demo event's id.
	 *
	 * @throws ReservationException {@code DEMO_NOT_AVAILABLE} if the demo is off or its event doesn't exist
	 */
	public UUID demoEventId() {
		if (!settings.enabled()) {
			throw new ReservationException(ErrorCode.DEMO_NOT_AVAILABLE, "the demo is turned off on this server");
		}
		UUID id = demoEventId.get();
		if (id != null) {
			return id;
		}
		Event event = events.findByName(settings.eventName()).orElseThrow(() -> new ReservationException(
				ErrorCode.DEMO_NOT_AVAILABLE, "the demo event has not been created yet"));
		demoEventId.set(event.id());
		return event.id();
	}

	/**
	 * Puts every seat of the demo event back to AVAILABLE: active holds become RELEASED and
	 * confirmed bookings CANCELLED, in one transaction. After it commits, the active strategy
	 * drops its Redis keys for those holds and bookings, the cached seat map is dropped, and
	 * every browser watching the event is told to reload.
	 */
	public ResetResult reset() {
		UUID eventId = demoEventId();
		record Changed(List<Hold> holds, List<Booking> bookings, int seatsFreed) {
		}
		Changed changed = tx.execute(status -> {
			List<Hold> activeHolds = holds.lockActiveOfEvent(eventId);
			List<Booking> confirmed = bookings.lockConfirmedOfEvent(eventId);
			if (!activeHolds.isEmpty()) {
				holds.markReleased(activeHolds.stream().map(Hold::id).toList());
			}
			confirmed.forEach(booking -> bookings.markCancelled(booking.id()));
			int seatsFreed = eventSeats.releaseAllSeats(eventId);
			return new Changed(activeHolds, confirmed, seatsFreed);
		});

		SeatHoldStrategy strategy = strategies.active();
		changed.holds().forEach(hold -> strategy.seatsReleased(eventId, hold.id(), hold.seatIds()));
		changed.bookings().forEach(booking -> strategy.seatsReleased(eventId, booking.holdId(), booking.seatIds()));
		seatMapCache.evict(eventId);
		seatChanges.reset(eventId);
		log.info("Demo event reset: {} holds released, {} bookings cancelled, {} seats freed",
				changed.holds().size(), changed.bookings().size(), changed.seatsFreed());
		return new ResetResult(eventId, changed.holds().size(), changed.bookings().size(), changed.seatsFreed());
	}

	/** Demo settings, for the page. */
	public ReservationProperties.Demo settings() {
		return settings;
	}

	/** Runs inside {@link #ensureDemoEvent}'s transaction; VenueService and EventService join it. */
	private UUID createDemoEvent() {
		var venue = venueService.createVenue("Demo Hall", DEMO_LAYOUT);
		Instant startsAt = Instant.now().plus(Duration.ofDays(30)).truncatedTo(ChronoUnit.HOURS);
		UUID id = eventService.createEvent(venue.id(), settings.eventName(), startsAt, EventStatus.ON_SALE, DEMO_PRICES)
				.event().id();
		log.info("Created the demo event {} ({} seats)", id, venue.seatCount());
		return id;
	}

	private static List<VenueLayout.Row> rows(String... labels) {
		return Arrays.stream(labels).map(label -> new VenueLayout.Row(label, SEATS_PER_ROW)).toList();
	}
}
