package com.example.sleepplayer;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Binder;
import android.os.Build;
import android.os.CountDownTimer;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.support.v4.media.MediaMetadataCompat;
import android.support.v4.media.session.MediaSessionCompat;
import android.support.v4.media.session.PlaybackStateCompat;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.media.session.MediaButtonReceiver;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutorService;import java.util.concurrent.Executors;

/**
 * Foreground-Service für die Audio-Wiedergabe.
 *
 * Verantwortlich für:
 * - MediaPlayer Verwaltung
 * - MediaSession (Kopfhörer-Tasten)
 * - Sleep-Timer (CountDownTimer)
 * - Audio Focus
 * - WakeLock
 * - Foreground Notification
 */
public class PlaybackService extends Service {

    private static final String TAG = "PlaybackService";

    /** Intent-Action die HeartbeatReceiver an den Service schickt. */
    public static final String ACTION_SLEEP_HEARTBEAT = "com.example.sleepplayer.ACTION_SLEEP_HEARTBEAT";

    /** Dauer des Fade-outs in Millisekunden (letzte 60 Sekunden vor Timer-Ende). */
    private static final long FADE_OUT_DURATION_MS = 60_000L;

    /** Intervall für den Sleep-Mode-Heartbeat (hält MediaSession im Doze-Mode "warm"). */
    private static final long SLEEP_HEARTBEAT_INTERVAL_MS = 3 * 60 * 1000L;

    // Binder für Activity-Kommunikation
    private final IBinder binder = new LocalBinder();

    /** Hintergrund-Thread für MediaStore-Abfragen (verhindert Main-Thread I/O / ANR). */
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
    /** Handler zum Zurückwechseln auf den Main-Thread nach I/O. */
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private MediaPlayer mediaPlayer;
    private MediaSessionCompat mediaSession;
    private AudioManager audioManager;
    private AudioDeviceCallback audioDeviceCallback;
    private AudioFocusRequest audioFocusRequest;
    private TrackSelector trackSelector;
    private PrefsManager prefsManager;
    private MeditationLog meditationLog;
    /** Dauerhafte Historie für Schlaf-Verlauf und Statistik. */
    private PlaybackHistory history;

    private CountDownTimer sleepTimer;
    private long timerMillisRemaining = 0;
    private int timerTotalMinutes = 30;
    private boolean isTimerRunning = false;

    private float currentVolume = 0.15f;
    private boolean isPlaying = false;
    private boolean isRandomMode = true;

    /**
     * Generations-Zähler zur Vermeidung von Race-Conditions beim asynchronen Track-Laden.
     *
     * Problem ohne diesen Zähler:
     *   1. Track A läuft zu Ende → onCompletion → startRandomPlayback() startet IO-Thread
     *   2. Nutzer wählt währenddessen Track B aus → playTrackInternal(B) läuft sofort
     *   3. IO-Thread fertig → mainHandler.post(playTrackInternal(random)) → überschreibt B!
     *
     * Lösung: playTrackInternal() inkrementiert den Zähler. Der async-Callback prüft
     * ob der Zähler noch passt; falls nicht, wird der veraltete Aufruf verworfen.
     */
    private int playbackGeneration = 0;

    // Fade-out Zustand
    private boolean isFadingOut = false;
    private float volumeBeforeFade = 0f;

    /**
     * Normalisierungs-Gain des aktuell spielenden Tracks (1.0 = keine Änderung).
     * Wird in playTrackInternal() gesetzt.
     */
    private float currentTrackGain = 1.0f;

    /** Normalisierungs-Daten (Referenz-Track + Gain-Offsets). */
    private NormalizationStore normalizationStore;

    /**
     * WakeLock auf Service-Ebene – hält die CPU wach, damit der Service im
     * Hintergrund nicht vom System in einen Zustand versetzt wird, in dem er
     * keine Intents mehr empfangen kann.
     *
     * PARTIAL_WAKE_LOCK: CPU läuft, Bildschirm darf aus → batterieschonend.
     * Wird bei echter Wiedergabe und im Schlafmodus (Timer abgelaufen, aber Service
     * noch aktiv) gehalten; wird nur in stopPlayback() / onDestroy() freigegeben.
     */
    private PowerManager.WakeLock serviceWakeLock;


    private TrackSelector.TrackInfo currentTrack;

    /** Sprachsynthese für Zeitansage beim Timer-Start. */
    private TtsHelper ttsHelper;

    /** Steuerung der 4-7-8 Atemübung. */
    private MeditationController meditationController;

    // Callback-Interface für UI-Updates
    private PlaybackCallback callback;

    public interface PlaybackCallback {
        void onTrackChanged(TrackSelector.TrackInfo track);
        void onPlaybackStateChanged(boolean isPlaying);
        void onTimerTick(long millisRemaining);
        void onTimerFinished();
        /** Wird aufgerufen wenn der Meditations-Modus ein-/ausgeschaltet wird. */
        default void onMeditationStateChanged(boolean active, MeditationController.Phase phase, int cycle) {}
        /**
         * Wird aufgerufen wenn die Zeitansage (TTS) startet/endet – auch bei
         * sehr geringer/stummgeschalteter Lautstärke soll die UI sichtbar reagieren,
         * damit erkennbar ist dass der Play-Befehl angekommen ist.
         */
        default void onAnnouncementStateChanged(boolean speaking) {}
    }

    /**
     * Callback-Interface für die MeditationActivity (Animations-UI).
     * Wird von der Activity registriert solange sie sichtbar ist.
     */
    public interface MeditationUICallback {
        void onMeditationPhaseChanged(MeditationController.Phase phase, int cycle);
        void onMeditationDone();
        void onMeditationStopped();
    }

    private volatile MeditationUICallback meditationUICallback;

    private final BroadcastReceiver noisyAudioReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(android.content.Context context, Intent intent) {
            if (intent == null || !AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                return;
            }

            boolean hasActiveAudio = isPlaying || isMeditating() || mediaPlayer != null || currentTrack != null;
            if (!hasActiveAudio) {
                Log.d(TAG, "Kopfhörer entfernt, aber nichts aktiv – ignoriere");
                return;
            }

            Log.d(TAG, "Kopfhörer entfernt – stoppe Wiedergabe und Meditation");
            stopAllPlaybackAndMeditation(PlaybackHistory.EndReason.OUTPUT_REMOVED);
        }
    };

    public void setMeditationUICallback(MeditationUICallback cb) {
        meditationUICallback = cb;
    }

    public class LocalBinder extends Binder {
        public PlaybackService getService() {
            return PlaybackService.this;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        Log.d(TAG, "Service created (instance=" + System.identityHashCode(this) + ")");

        prefsManager = new PrefsManager(this);
        meditationLog = new MeditationLog(this);
        history = PlaybackHistory.getInstance(this);
        trackSelector = new TrackSelector(this);
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        normalizationStore = new NormalizationStore(this);

        // Meditations-Controller initialisieren
        meditationController = new MeditationController(this, new MeditationController.MeditationCallback() {
            @Override
            public void onPhaseChanged(MeditationController.Phase phase, int cycle) {
                Log.d(TAG, "Meditation Phase: " + phase + " Zyklus " + cycle);
                if (callback != null) {
                    callback.onMeditationStateChanged(true, phase, cycle);
                }
                if (meditationUICallback != null) {
                    meditationUICallback.onMeditationPhaseChanged(phase, cycle);
                }
            }
            @Override
            public void onMeditationFinished() {
                Log.d(TAG, "Meditation beendet");
                history.endMeditation(PlaybackHistory.EndReason.COMPLETED);
                if (callback != null) {
                    callback.onMeditationStateChanged(false,
                            MeditationController.Phase.FINISHED, 0);
                }
                if (meditationUICallback != null) {
                    meditationUICallback.onMeditationDone();
                }
                // Automatisch zurück in den normalen Schlafmodus wechseln
                showSleepModeNotification();
            }
        });

        // Notification Channel erstellen
        NotificationHelper.createChannel(this);

        IntentFilter noisyIntentFilter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(noisyAudioReceiver, noisyIntentFilter, RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(noisyAudioReceiver, noisyIntentFilter);
        }

        // Erkennt Geräte-Wechsel (Kopfhörer ab/angesteckt, Bluetooth ver-/entbunden) in Echtzeit –
        // auch während der Service im Hintergrund/Sleep-Mode läuft. Nötig für die
        // Stummschalt-Funktion (effectiveVolume()) und zum Diagnose-Logging.
        audioDeviceCallback = new AudioDeviceCallback() {
            @Override
            public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
                onAudioRouteChanged();
                // Gerät nach Doze/USB-Suspend wieder aktiv → Routing neu binden
                if (mediaPlayer != null) {
                    applyPreferredOutputDevice(mediaPlayer);
                }
            }

            @Override
            public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
                onAudioRouteChanged();
            }
        };
        audioManager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler);

        // Service-WakeLock initialisieren (noch nicht acquiren)
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        serviceWakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "SleepPlayer:ServiceWakeLock");
        serviceWakeLock.setReferenceCounted(false);

        // MediaSession erstellen (MUSS vor startForeground() stehen!)
        mediaSession = new MediaSessionCompat(this, "SleepPlayer");
        mediaSession.setCallback(new MediaSessionCallback(this));
        mediaSession.setFlags(
                MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS
                        | MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS);
        mediaSession.setActive(true);

        // Initialen PlaybackState setzen – ohne diesen ignoriert Android
        // die MediaSession beim allerersten Kopfhörer-Tastendruck
        updatePlaybackState(PlaybackStateCompat.STATE_STOPPED);

        // Sofort als Foreground-Service starten – stellt sicher dass die MediaSession
        // von Anfang an Kopfhörer-Tasten empfängt, auch beim allerersten App-Start
        // ohne vorherigen Track. Der Service bleibt so immer erreichbar.
        // WICHTIG: erst NACH mediaSession-Initialisierung aufrufen!
        Notification initialNotification = NotificationHelper.buildNotification(
                this, mediaSession, getString(R.string.app_name), false);
        startForeground(NotificationHelper.NOTIFICATION_ID, initialNotification);

        // Audio Focus Request
        AudioAttributes audioAttributes = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();

        audioFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(audioAttributes)
                .setOnAudioFocusChangeListener(this::onAudioFocusChange)
                .build();

        // Gespeicherte Lautstärke laden
        int savedProgress = prefsManager.getVolume();
        currentVolume = VolumeHelper.progressToVolume(savedProgress);

        // Gespeicherten Wiedergabe-Modus laden
        isRandomMode = prefsManager.isRandomMode();

        // Gespeicherte Timer-Dauer laden
        timerTotalMinutes = prefsManager.getTimerMinutes();

        // TTS initialisieren (asynchron – bereit bevor der erste Timer gestartet wird)
        ttsHelper = new TtsHelper(this);

        // Track-Liste im Hintergrund vorladen, damit beim ersten Abspielen
        // KEIN MediaStore-Query auf dem Main-Thread nötig ist (ANR-Prävention).
        ioExecutor.execute(() -> {
            List<TrackSelector.TrackInfo> tracks = trackSelector.getAllTracks();
            Log.d(TAG, "Track-Cache vorgeladen: " + tracks.size() + " Titel");
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        LogManager lm = LogManager.getInstance(this);
        String action = intent != null ? intent.getAction() : null;
        lm.log(TAG, "onStartCommand: action=" + action
                + " | flags=" + flags + " | startId=" + startId
                + " | isPlaying=" + isPlaying
                + " | timerRunning=" + isTimerRunning
                + " | meditating=" + isMeditating()
                + " | wakeLock=" + (serviceWakeLock != null && serviceWakeLock.isHeld()));

        if (intent != null) {
            if (NotificationHelper.ACTION_PLAY_PAUSE.equals(action)) {
                togglePlayPause();
            } else if (NotificationHelper.ACTION_STOP.equals(action)) {
                stopAllPlaybackAndMeditation();
            } else if (NotificationHelper.ACTION_DISMISS.equals(action)) {
                lm.log(TAG, "ACTION_DISMISS → Service wird beendet");
                stopAllPlaybackAndMeditation();
            } else if (ACTION_SLEEP_HEARTBEAT.equals(action)) {
                handleHeartbeat();
            } else {
                lm.log(TAG, "onStartCommand: Weitergabe an MediaButtonReceiver");
                MediaButtonReceiver.handleIntent(mediaSession, intent);
            }
        }

        return START_STICKY;
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onDestroy() {
        Log.d(TAG, "Service destroyed (instance=" + System.identityHashCode(this) + ")");
        ioExecutor.shutdownNow();
        stopSleepHeartbeat();
        stopTimerInternal();
        history.endMusic(PlaybackHistory.EndReason.ABORTED);
        history.endMeditation(PlaybackHistory.EndReason.ABORTED);
        releaseMediaPlayer();
        if (ttsHelper != null) {
            ttsHelper.release();
            ttsHelper = null;
        }
        try {
            unregisterReceiver(noisyAudioReceiver);
        } catch (IllegalArgumentException ignored) {
            // Receiver war bereits abgemeldet oder nie registriert
        }
        if (audioDeviceCallback != null) {
            audioManager.unregisterAudioDeviceCallback(audioDeviceCallback);
            audioDeviceCallback = null;
        }
        if (meditationController != null) {
            meditationController.release();
            meditationController = null;
        }
        if (mediaSession != null) {
            mediaSession.setActive(false);
            mediaSession.release();
        }
        abandonAudioFocus();
        releaseServiceWakeLock();
        super.onDestroy();
    }

    // ===== Öffentliche Methoden für Activity und MediaSessionCallback =====

    public void setCallback(PlaybackCallback callback) {
        this.callback = callback;
    }

    /**
     * Spielt den nächsten Titel ab – zufällig oder aktuellen wiederholen,
     * je nach aktuellem Modus.
     *
     * WICHTIG: Die MediaStore-Abfrage läuft auf einem Hintergrund-Thread,
     * um ANR auf dem Main-Thread zu verhindern.
     */
    public void startRandomPlayback() {
        Log.d(TAG, "startRandomPlayback() – isRandomMode=" + isRandomMode
                + ", currentTrack=" + (currentTrack != null ? currentTrack.title : "null"));
        if (isRandomMode) {
            // Generation zum Zeitpunkt dieses Aufrufs merken
            final int generation = playbackGeneration;
            ioExecutor.execute(() -> {
                TrackSelector.TrackInfo track = trackSelector.getNextTrack();
                Log.d(TAG, "Nächster Track ausgewählt: "
                        + (track != null ? track.title : "keiner!"));
                mainHandler.post(() -> {
                    // Nur abspielen wenn kein direkter Track-Wechsel dazwischengekommen ist
                    if (generation != playbackGeneration) {
                        Log.d(TAG, "startRandomPlayback: Generation veraltet – abgebrochen "
                                + "(war=" + generation + ", aktuell=" + playbackGeneration + ")");
                        return;
                    }
                    if (track != null) {
                        playTrackInternal(track);
                    } else {
                        Log.w(TAG, "Keine Tracks verfügbar – Wiedergabe gestoppt");
                    }
                });
            });
        } else {
            repeatCurrentTrack();
        }
    }

    /**
     * Wiederholt den aktuellen Track (Einzeltitel-Wiederholung).
     * Falls noch kein Track gespielt wurde, startet einen zufälligen.
     */
    private void repeatCurrentTrack() {
        if (currentTrack != null) {
            Log.d(TAG, "repeatCurrentTrack: " + currentTrack.title);
            playTrackInternal(currentTrack);
        } else {
            Log.d(TAG, "repeatCurrentTrack: kein aktueller Track – lade zufällig");
            final int generation = playbackGeneration;
            ioExecutor.execute(() -> {
                TrackSelector.TrackInfo track = trackSelector.getNextTrack();
                mainHandler.post(() -> {
                    if (generation != playbackGeneration) {
                        Log.d(TAG, "repeatCurrentTrack: Generation veraltet – abgebrochen");
                        return;
                    }
                    if (track != null) {
                        playTrackInternal(track);
                    }
                });
            });
        }
    }

    /**
     * Spielt einen bestimmten Track ab (z.B. direkte Selektion aus der Liste).
     * Wenn der Player gerade nicht läuft (neuer Start), wird zuerst die Uhrzeit angesagt.
     * Wenn bereits ein Track läuft (Wechsel), startet der neue Track sofort ohne Ansage.
     */
    public void playTrack(TrackSelector.TrackInfo track) {
        if (!isPlaying) {
            speakTimeAndThen(() -> playTrackInternal(track));
        } else {
            playTrackInternal(track);
        }
    }

    /**
     * Interne Wiedergabe-Implementierung.
     *
     * Verwendet eine lokale 'player'-Variable anstelle von 'mediaPlayer',
     * um veraltete Callbacks (von einem bereits ersetzten MediaPlayer) sicher
     * zu erkennen und zu ignorieren.
     */
    private void playTrackInternal(TrackSelector.TrackInfo track) {
        if (track == null) {
            Log.w(TAG, "playTrackInternal: track ist null, abgebrochen");
            return;
        }
        stopSleepHeartbeat();
        // Generation inkrementieren → macht alle laufenden async-Anfragen ungültig
        playbackGeneration++;
        Log.d(TAG, "playTrackInternal: " + track.title + " / " + track.artist
                + " (generation=" + playbackGeneration + ")");

        // Audio Focus anfordern
        int result = audioManager.requestAudioFocus(audioFocusRequest);
        if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            Log.w(TAG, "Audio Focus nicht erhalten – Wiedergabe abgebrochen");
            return;
        }

        // Service-WakeLock halten – verhindert, dass der Service vom System
        // "eingeschläfert" wird und keine Intents mehr empfangen kann
        acquireServiceWakeLock();

        // Alten Player stoppen und freigeben
        releaseMediaPlayer();

        // Normalisierungs-Gain für diesen Track laden
        currentTrackGain = normalizationStore.getGain(track.uri.toString());
        Log.d(TAG, "Track-Gain: " + currentTrackGain + "× für " + track.title);

        try {
            MediaPlayer player = new MediaPlayer();
            mediaPlayer = player; // sofort setzen, damit Stale-Check funktioniert

            player.setAudioAttributes(
                    new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build());
            player.setDataSource(this, track.uri);
            player.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK);
            applyPreferredOutputDevice(player);
            player.setVolume(effectiveVolume(currentVolume), effectiveVolume(currentVolume));

            player.setOnPreparedListener(mp -> {
                // Sicherheitscheck: Wurde dieser Player inzwischen ersetzt?
                if (mediaPlayer != player) {
                    Log.w(TAG, "onPrepared: Player wurde bereits ersetzt, ignoriere");
                    return;
                }
                Log.d(TAG, "onPrepared: starte '" + track.title + "'");
                mp.start();
                isPlaying = true;
                currentTrack = track;
                history.startMusic(track);

                updatePlaybackState(PlaybackStateCompat.STATE_PLAYING);
                updateMediaMetadata(track);
                showNotification();

                if (callback != null) {
                    callback.onTrackChanged(track);
                    callback.onPlaybackStateChanged(true);
                }

                // Timer starten falls noch nicht läuft
                if (!isTimerRunning) {
                    Log.d(TAG, "Timer noch nicht aktiv – starte Timer");
                    startTimer(timerTotalMinutes);
                }
            });

            player.setOnCompletionListener(mp -> {
                // Sicherheitscheck: Wurde dieser Player inzwischen ersetzt?
                if (mediaPlayer != player) {
                    Log.w(TAG, "onCompletion: Player wurde bereits ersetzt, ignoriere");
                    return;
                }
                Log.d(TAG, "onCompletion: '" + track.title + "' fertig – nächster Track");
                history.endMusic(PlaybackHistory.EndReason.TRACK_END);
                startRandomPlayback();
            });

            player.setOnErrorListener((mp, what, extra) -> {
                Log.e(TAG, "MediaPlayer Fehler: what=" + what + " extra=" + extra
                        + " track='" + track.title + "'");
                if (mediaPlayer != player) {
                    Log.w(TAG, "onError: Player wurde bereits ersetzt, ignoriere");
                    return true;
                }
                history.endMusic(PlaybackHistory.EndReason.ERROR);
                // Bei Fehler: nächsten Track versuchen
                startRandomPlayback();
                return true;
            });

            Log.d(TAG, "prepareAsync() gestartet für: " + track.title);
            player.prepareAsync();

        } catch (IOException e) {
            Log.e(TAG, "IOException beim Laden: " + track.title, e);
            // Nächsten Track versuchen
            startRandomPlayback();
        } catch (Exception e) {
            Log.e(TAG, "Unerwarteter Fehler in playTrackInternal", e);
        }
    }

    /**
     * Toggle Play/Pause – wird von der Kopfhörer-Taste aufgerufen.
     * Spricht zuerst die aktuelle Uhrzeit an (passend zur Track-Lautstärke),
     * startet danach den Track bzw. setzt die Wiedergabe fort.
     */
    public void togglePlayPause() {
        LogManager.getInstance(this).log(TAG, "togglePlayPause()"
                + " | isPlaying=" + isPlaying
                + " | hasPlayer=" + (mediaPlayer != null)
                + " | currentTrack=" + (currentTrack != null ? currentTrack.title : "null")
                + " | isMeditating=" + isMeditating()
                + " | isTimerRunning=" + isTimerRunning
                + " | isFadingOut=" + isFadingOut
                + " | wakeLock=" + (serviceWakeLock != null && serviceWakeLock.isHeld()));

        // Wenn Meditation läuft → Pause = Meditation beenden, zurück in Schlafmodus
        if (isMeditating()) {
            Log.d(TAG, "togglePlayPause: Meditation läuft → stoppe Meditation");
            stopMeditation();
            return;
        }

        if (isPlaying) {
            pausePlayback();
        } else {
            if (mediaPlayer == null || currentTrack == null) {
                // Neuer Start: TTS → dann Track laden
                speakTimeAndThen(() -> {
                    startRandomPlayback();
                    // Timer startet in onPrepared falls noch nicht aktiv;
                    // hier sicherheitshalber auch direkt (doppelt-sicher):
                    if (!isTimerRunning) restartTimer();
                });
            } else {
                // Fortsetzen nach Pause: TTS → dann resume
                speakTimeAndThen(() -> {
                    resumePlayback();
                    restartTimer();
                });
            }
        }
    }

    /**
     * Spricht die aktuelle Uhrzeit (mit Track-Lautstärke) und ruft danach {@code action} aus.
     * Falls TTS deaktiviert, nicht verfügbar, oder das aktuelle Ausgabegerät laut
     * Einstellungen stummgeschaltet ist, wird {@code action} sofort ausgeführt.
     */
    private void speakTimeAndThen(Runnable action) {
        if (ttsHelper != null && prefsManager.isTtsEnabled() && !isCurrentOutputSuppressed()) {
            if (callback != null) callback.onAnnouncementStateChanged(true);
            ttsHelper.speakCurrentTime(currentVolume, () -> {
                if (callback != null) callback.onAnnouncementStateChanged(false);
                action.run();
            });
        } else {
            action.run();
        }
    }

    /**
     * Pausiert die Wiedergabe.
     */
    public void pausePlayback() {
        pausePlayback(PlaybackHistory.EndReason.PAUSE);
    }

    private void pausePlayback(PlaybackHistory.EndReason reason) {
        Log.d(TAG, "pausePlayback() – isPlaying=" + isPlaying + ", Grund=" + reason);
        if (mediaPlayer != null && isPlaying) {
            history.endMusic(reason);
            try {
                mediaPlayer.pause();
            } catch (IllegalStateException e) {
                Log.e(TAG, "IllegalStateException in pausePlayback()", e);
                // Player in unerwartetem Zustand – freigeben
                releaseMediaPlayer();
            }
            isPlaying = false;
            updatePlaybackState(PlaybackStateCompat.STATE_PAUSED);
            showNotification();

            if (callback != null) {
                callback.onPlaybackStateChanged(false);
            }
        }
    }

    /**
     * Setzt die Wiedergabe fort.
     * Falls der MediaPlayer nach langer Pause in einem ungültigen Zustand ist,
     * wird er freigegeben und der Track neu geladen (Recovery).
     */
    public void resumePlayback() {
        Log.d(TAG, "resumePlayback() – isPlaying=" + isPlaying
                + ", hasPlayer=" + (mediaPlayer != null)
                + ", currentTrack=" + (currentTrack != null ? currentTrack.title : "null")
                + ", isFadingOut=" + isFadingOut
                + ", wakeLockHeld=" + (serviceWakeLock != null && serviceWakeLock.isHeld()));
        if (mediaPlayer != null && !isPlaying) {
            // Audio Focus erneut anfordern
            int result = audioManager.requestAudioFocus(audioFocusRequest);
            if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                Log.w(TAG, "Audio Focus nicht erhalten in resumePlayback() – result=" + result);
                return;
            }
            // Routing erneut erzwingen – falls sich das Ausgabegerät während der Pause geändert hat
            applyPreferredOutputDevice(mediaPlayer);
            // Lautstärke wiederherstellen – nach Fade-out ist sie nahe 0
            mediaPlayer.setVolume(effectiveVolume(currentVolume), effectiveVolume(currentVolume));
            try {
                mediaPlayer.start();
            } catch (IllegalStateException e) {
                Log.e(TAG, "IllegalStateException in resumePlayback() – Player ungültig nach langer Pause", e);
                // Recovery: Player freigeben und Track neu laden
                Log.d(TAG, "resumePlayback Recovery: starte Track neu – " + (currentTrack != null ? currentTrack.title : "null"));
                releaseMediaPlayer();
                if (currentTrack != null) {
                    playTrackInternal(currentTrack);
                } else {
                    startRandomPlayback();
                }
                return;
            }
            isPlaying = true;
            history.startMusic(currentTrack);
            // WakeLock wieder acquirieren da wir aktiv spielen
            acquireServiceWakeLock();
            updatePlaybackState(PlaybackStateCompat.STATE_PLAYING);
            showNotification();

            if (callback != null) {
                callback.onPlaybackStateChanged(true);
            }
            Log.d(TAG, "resumePlayback() erfolgreich – " + (currentTrack != null ? currentTrack.title : "?"));
        } else {
            Log.w(TAG, "resumePlayback() ignoriert: isPlaying=" + isPlaying
                    + ", mediaPlayer=" + (mediaPlayer != null ? "vorhanden" : "null"));
        }
    }

    /**
     * Stoppt die Wiedergabe vollständig und beendet den Service.
     */
    public void stopPlayback() {
        Log.d(TAG, "stopPlayback()");
        history.endMusic(PlaybackHistory.EndReason.STOP);
        stopSleepHeartbeat();
        stopTimerInternal();
        releaseMediaPlayer();
        isPlaying = false;
        currentTrack = null;
        abandonAudioFocus();
        releaseServiceWakeLock();

        updatePlaybackState(PlaybackStateCompat.STATE_STOPPED);

        if (callback != null) {
            callback.onPlaybackStateChanged(false);
            callback.onTimerFinished();
        }

        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    /** Stoppt sowohl Track-Wiedergabe als auch Meditation und beendet den Service. */
    public void stopAllPlaybackAndMeditation() {
        stopAllPlaybackAndMeditation(PlaybackHistory.EndReason.STOP);
    }

    private void stopAllPlaybackAndMeditation(PlaybackHistory.EndReason reason) {
        Log.d(TAG, "stopAllPlaybackAndMeditation() – Grund=" + reason);
        history.endMusic(reason);
        history.endMeditation(reason);
        stopSleepHeartbeat();

        boolean wasMeditating = isMeditating();
        int meditationCycle = meditationController != null ? meditationController.getCycleCount() : 0;

        if (wasMeditating && meditationController != null) {
            meditationController.stop();
            if (callback != null) {
                callback.onMeditationStateChanged(false,
                        MeditationController.Phase.FINISHED, meditationCycle);
            }
            if (meditationUICallback != null) {
                meditationUICallback.onMeditationStopped();
            }
        }

        stopTimerInternal();
        releaseMediaPlayer();
        isPlaying = false;
        currentTrack = null;
        abandonAudioFocus();
        releaseServiceWakeLock();

        updatePlaybackState(PlaybackStateCompat.STATE_STOPPED);

        if (callback != null) {
            callback.onPlaybackStateChanged(false);
            callback.onTimerFinished();
        }

        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    /**
     * Springt zum nächsten zufälligen Track.
     */
    public void skipToNext() {
        Log.d(TAG, "skipToNext()");
        startRandomPlayback();
    }

    /**
     * Lautstärke einen Schritt erhöhen oder senken (Kopfhörer-Lautstärke-Taste, Einzelklick).
     * Speichert den neuen Wert in den Prefs damit er nach einem Neustart erhalten bleibt.
     */
    public void adjustVolume(boolean up) {
        int progress = VolumeHelper.volumeToProgress(currentVolume);
        int step = 10; // 10 von 200 Steps ≈ 5% der Skala
        progress = up ? Math.min(VolumeHelper.SEEK_BAR_MAX, progress + step)
                      : Math.max(0, progress - step);
        setVolume(VolumeHelper.progressToVolume(progress));
        prefsManager.saveVolume(progress);
        LogManager.getInstance(this).log(TAG, "adjustVolume: " + (up ? "+" : "-")
                + " → progress=" + progress + " volume=" + String.format("%.3f", currentVolume));
    }

    /**
     * Springt zum Anfang des aktuellen Tracks (Doppelklick Leiser).
     */
    public void seekToBeginning() {
        LogManager.getInstance(this).log(TAG, "seekToBeginning()"
                + " | currentTrack=" + (currentTrack != null ? currentTrack.title : "null"));
        seekTo(0);
    }

    // ===== Meditation =====

    /**
     * Schaltet die 4-7-8 Atemübung ein oder aus.
     * Beim Einschalten wird die Musikwiedergabe pausiert.
     * Beim Ausschalten kehrt der Service in den normalen Schlafmodus zurück.
     */
    public void toggleMeditation() {
        if (meditationController != null && meditationController.isRunning()) {
            stopMeditation();
        } else {
            startMeditation();
        }
    }

    /** Startet die Atemübung (pausiert laufende Wiedergabe). */
    public void startMeditation() {
        Log.d(TAG, "startMeditation()");

        if (meditationController == null || meditationController.isRunning()) {
            return;
        }

        // Sleep-Timer stoppen – darf während Meditation nicht die Notification überschreiben
        stopTimerInternal();
        stopSleepHeartbeat();

        // Musik anhalten und Audio-Focus freigeben, damit Meditations-Töne ungestört spielen
        if (isPlaying) {
            pausePlayback(PlaybackHistory.EndReason.MEDITATION);
        }
        abandonAudioFocus();

        // Lautstärke: mindestens 30%, damit die Töne deutlich hörbar sind
        float vol = Math.max(0.30f, currentVolume);
        meditationController.start(vol);
        history.startMeditation();

        // Sitzung für heute loggen
        meditationLog.logToday();

        // Notification aktualisieren
        showMeditationNotification();
        // Die MeditationActivity wird von MainActivity.onMeditationStateChanged() gestartet.
        // Durch den PREPARE-Callback passiert das jetzt sofort und identisch für UI/Headset.
    }

    /** Stoppt die Atemübung. */
    public void stopMeditation() {
        Log.d(TAG, "stopMeditation()");
        if (meditationController == null || !meditationController.isRunning()) {
            return;
        }
        int cycle = meditationController.getCycleCount();
        meditationController.stop();
        history.endMeditation(PlaybackHistory.EndReason.PAUSE);
        if (callback != null) {
            callback.onMeditationStateChanged(false,
                    MeditationController.Phase.FINISHED, cycle);
        }
        if (meditationUICallback != null) {
            meditationUICallback.onMeditationStopped();
        }
        // Schlafmodus-Notification wiederherstellen
        showSleepModeNotification();
    }

    /** Gibt zurück ob die Atemübung gerade läuft. */
    public boolean isMeditating() {
        return meditationController != null && meditationController.isRunning();
    }

    /** Aktuelle Meditationsphase für Activities, die sich verspätet verbinden. */
    public MeditationController.Phase getCurrentMeditationPhase() {
        return meditationController != null
                ? meditationController.getCurrentPhase()
                : MeditationController.Phase.FINISHED;
    }

    /** Aktueller Meditationszyklus für spätes UI-Sync. */
    public int getCurrentMeditationCycle() {
        return meditationController != null ? meditationController.getCycleCount() : 0;
    }

    /**
     * Setzt die Lautstärke (0.0 bis 1.0).
     * Wird der Wert manuell geändert, wird ein laufender Fade-out abgebrochen.
     */
    public void setVolume(float volume) {
        currentVolume = Math.max(0.0f, Math.min(1.0f, volume));
        // Manueller Eingriff bricht den Fade-out ab
        if (isFadingOut) {
            isFadingOut = false;
            Log.d(TAG, "Fade-out abgebrochen durch manuellen Lautstärke-Eingriff");
        }
        if (mediaPlayer != null) {
            mediaPlayer.setVolume(effectiveVolume(currentVolume), effectiveVolume(currentVolume));
        }
    }

    /**
     * Setzt die Timer-Dauer und startet den Timer.
     * Gibt beim Start die aktuelle Uhrzeit per Sprachsynthese aus.
     */
    public void startTimer(int minutes) {
        timerTotalMinutes = minutes;
        prefsManager.saveTimerMinutes(minutes);

        stopTimerInternal();

        long millis = minutes * 60L * 1000L;
        timerMillisRemaining = millis;
        isTimerRunning = true;
        isFadingOut = false; // Fade-out-Zustand zurücksetzen

        Log.d(TAG, "Timer gestartet: " + minutes + " Minuten");


        sleepTimer = new CountDownTimer(millis, 1000) {
            @Override
            public void onTick(long millisUntilFinished) {
                timerMillisRemaining = millisUntilFinished;

                // === Fade-out Logik ===
                if (!isFadingOut && millisUntilFinished <= FADE_OUT_DURATION_MS) {
                    // Fade-out beginnt: Lautstärke für nächsten Start speichern
                    isFadingOut = true;
                    volumeBeforeFade = currentVolume;
                    prefsManager.saveVolume(VolumeHelper.volumeToProgress(currentVolume));
                    Log.d(TAG, "Fade-out gestartet. Lautstärke gespeichert: " + currentVolume);
                }
                if (isFadingOut && volumeBeforeFade > 0f) {
                    float fadeFactor = (float) millisUntilFinished / FADE_OUT_DURATION_MS;
                    float fadedVolume = effectiveVolume(volumeBeforeFade * fadeFactor);
                    if (mediaPlayer != null) {
                        mediaPlayer.setVolume(fadedVolume, fadedVolume);
                    }
                }

                if (callback != null) {
                    callback.onTimerTick(millisUntilFinished);
                }
            }

            @Override
            public void onFinish() {
                isTimerRunning = false;
                timerMillisRemaining = 0;
                isFadingOut = false;
                Log.d(TAG, "Sleep-Timer abgelaufen – pausiere Wiedergabe");

                // Lautstärke wiederherstellen BEVOR pausiert wird,
                // damit beim nächsten Resume nicht der Fade-out-Wert (~0) im Player steckt
                if (mediaPlayer != null) {
                    mediaPlayer.setVolume(effectiveVolume(currentVolume), effectiveVolume(currentVolume));
                }

                // Wiedergabe pausieren (nicht komplett stoppen)
                pausePlayback(PlaybackHistory.EndReason.TIMER);

                // WakeLock freigeben: als Foreground-Service bleiben wir am Leben,
                // der Lock ist im Schlafmodus unnötig und würde den Akku belasten.
                releaseServiceWakeLock();

                if (callback != null) {
                    callback.onTimerFinished();
                }

                // *** KRITISCH: Foreground-Status BEIBEHALTEN ***
                // Statt stopForeground() zeigen wir eine spezielle "Schlafmodus"-Notification.
                // Nur so bleibt der Service als Foreground-Service am Leben und die
                // MediaSession empfängt weiterhin Kopfhörer-Tasten-Events – auch nach
                // langer Pause (z.B. nachts beim Wiedereinschlafen).
                // Der Nutzer kann die Notification wegwischen um den Service zu beenden.
                showSleepModeNotification();

                Log.d(TAG, "Sleep-Mode aktiv: WakeLock freigegeben, Foreground-Notification aktiv. "
                        + "MediaSession empfängt weiter Kopfhörer-Events."
                        + " | currentTrack=" + (currentTrack != null ? currentTrack.title : "null")
                        + " | mediaPlayer=" + (mediaPlayer != null ? "vorhanden" : "null"));
            }
        };
        sleepTimer.start();
    }

    /**
     * Startet den Timer mit der aktuellen Dauer neu.
     */
    public void restartTimer() {
        startTimer(timerTotalMinutes);
    }

    // ===== Getter =====

    public boolean isPlaying() {
        return isPlaying;
    }

    public boolean isRandomMode() {
        return isRandomMode;
    }

    /**
     * Setzt den Wiedergabe-Modus.
     * @param random true = zufällig, false = in Listenreihenfolge
     */
    public void setRandomMode(boolean random) {
        this.isRandomMode = random;
        prefsManager.saveRandomMode(random);
        Log.d(TAG, "Wiedergabe-Modus: " + (random ? "Zufall" : "Reihenfolge"));
    }

    public TrackSelector.TrackInfo getCurrentTrack() {
        return currentTrack;
    }

    /** Aktuelle Wiedergabeposition in Millisekunden (0 wenn kein Track). */
    public int getCurrentPosition() {
        if (mediaPlayer != null) {
            try {
                return mediaPlayer.getCurrentPosition();
            } catch (IllegalStateException e) {
                return 0;
            }
        }
        return 0;
    }

    /** Gesamtdauer des aktuellen Tracks in Millisekunden (0 wenn kein Track). */
    public int getDuration() {
        if (mediaPlayer != null) {
            try {
                int d = mediaPlayer.getDuration();
                return d > 0 ? d : 0;
            } catch (IllegalStateException e) {
                return 0;
            }
        }
        return 0;
    }

    /** Springt zur angegebenen Position in Millisekunden. */
    public void seekTo(int positionMs) {
        if (mediaPlayer != null) {
            try {
                mediaPlayer.seekTo(positionMs);
                Log.d(TAG, "seekTo: " + positionMs + "ms");
            } catch (IllegalStateException e) {
                Log.w(TAG, "seekTo: IllegalStateException", e);
            }
        }
    }

    public long getTimerMillisRemaining() {
        return timerMillisRemaining;
    }

    public boolean isTimerRunning() {
        return isTimerRunning;
    }

    public int getTimerTotalMinutes() {
        return timerTotalMinutes;
    }

    public TrackSelector getTrackSelector() {
        return trackSelector;
    }

    public MediaSessionCompat getMediaSession() {
        return mediaSession;
    }

    // ===== Private Hilfsmethoden =====

    private void releaseMediaPlayer() {
        if (mediaPlayer != null) {
            Log.d(TAG, "releaseMediaPlayer()");
            // Greift nur, wenn der Aufrufer keinen genaueren Grund gemeldet hat
            history.endMusic(PlaybackHistory.EndReason.TRACK_CHANGE);
            try {
                if (mediaPlayer.isPlaying()) {
                    mediaPlayer.stop();
                }
            } catch (IllegalStateException e) {
                Log.w(TAG, "IllegalStateException beim Stoppen des MediaPlayers", e);
            }
            try {
                mediaPlayer.release();
            } catch (Exception e) {
                Log.w(TAG, "Fehler beim Release des MediaPlayers", e);
            }
            mediaPlayer = null;
        }
    }    private void stopTimerInternal() {
        if (sleepTimer != null) {
            sleepTimer.cancel();
            sleepTimer = null;
        }
        // Falls ein Fade-out lief, Lautstärke wiederherstellen
        if (isFadingOut && mediaPlayer != null) {
            mediaPlayer.setVolume(effectiveVolume(currentVolume), effectiveVolume(currentVolume));
        }
        isFadingOut = false;
        isTimerRunning = false;
    }

    private void abandonAudioFocus() {
        if (audioFocusRequest != null) {
            audioManager.abandonAudioFocusRequest(audioFocusRequest);
        }
    }

    private void onAudioFocusChange(int focusChange) {
        String desc;
        switch (focusChange) {
            case AudioManager.AUDIOFOCUS_GAIN:                    desc = "GAIN"; break;
            case AudioManager.AUDIOFOCUS_LOSS:                    desc = "LOSS"; break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:          desc = "LOSS_TRANSIENT"; break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK: desc = "LOSS_CAN_DUCK"; break;
            default:                                              desc = "UNBEKANNT(" + focusChange + ")";
        }
        LogManager.getInstance(this).log(TAG, "AudioFocus: " + desc
                + " | isPlaying=" + isPlaying
                + " | isMeditating=" + isMeditating());
        switch (focusChange) {
            case AudioManager.AUDIOFOCUS_LOSS:
                pausePlayback(PlaybackHistory.EndReason.FOCUS_LOSS);
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                pausePlayback(PlaybackHistory.EndReason.FOCUS_LOSS);
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                if (mediaPlayer != null) {
                    mediaPlayer.setVolume(effectiveVolume(currentVolume) * 0.3f,
                            effectiveVolume(currentVolume) * 0.3f);
                }
                break;
            case AudioManager.AUDIOFOCUS_GAIN:
                if (mediaPlayer != null) {
                    mediaPlayer.setVolume(effectiveVolume(currentVolume), effectiveVolume(currentVolume));
                }
                // Nicht automatisch fortsetzen – Nutzer schläft vielleicht
                break;
        }
    }

    private void updatePlaybackState(int state) {
        if (mediaSession == null) return;

        long position = 0;
        if (mediaPlayer != null) {
            try {
                position = mediaPlayer.getCurrentPosition();
            } catch (IllegalStateException e) {
                // Ignore
            }
        }

        PlaybackStateCompat.Builder builder = new PlaybackStateCompat.Builder()
                .setActions(
                        PlaybackStateCompat.ACTION_PLAY
                                | PlaybackStateCompat.ACTION_PAUSE
                                | PlaybackStateCompat.ACTION_PLAY_PAUSE
                                | PlaybackStateCompat.ACTION_STOP
                                | PlaybackStateCompat.ACTION_SKIP_TO_NEXT)
                .setState(state, position, 1.0f);

        mediaSession.setPlaybackState(builder.build());
    }

    private void updateMediaMetadata(TrackSelector.TrackInfo track) {
        if (mediaSession == null || track == null) return;

        MediaMetadataCompat metadata = new MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, track.title)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, track.artist)
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, track.album)
                .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, track.duration)
                .build();

        mediaSession.setMetadata(metadata);
    }

    /**
     * Plant den AlarmManager-Heartbeat für den Sleep-Mode.
     * setAndAllowWhileIdle()/setExactAndAllowWhileIdle() wecken die CPU auch im
     * Doze-Mode auf — Handler.postDelayed() würde ohne WakeLock einschlafen.
     * Mit SCHEDULE_EXACT_ALARM-Permission wird exakt geplant: ohne sie wirft
     * Android in tiefem Doze die Maintenance-Windows für inexakte Alarme über
     * die Nacht auf mehrere Stunden hoch, wodurch der Heartbeat ausbleibt und
     * die MediaSession (und damit die Kopfhörer-Tasten) morgens tot ist.
     */
    private void startSleepHeartbeat() {
        stopSleepHeartbeat();
        scheduleHeartbeatAlarm();
        LogManager.getInstance(this).log(TAG, "Sleep-Heartbeat geplant ("
                + SLEEP_HEARTBEAT_INTERVAL_MS / 1000 + "s, AlarmManager)");
    }

    private void stopSleepHeartbeat() {
        AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
        if (am != null) {
            am.cancel(getHeartbeatPendingIntent());
        }
    }

    private PendingIntent getHeartbeatPendingIntent() {
        Intent intent = new Intent(this, HeartbeatReceiver.class);
        intent.setAction(ACTION_SLEEP_HEARTBEAT);
        return PendingIntent.getBroadcast(this, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private void scheduleHeartbeatAlarm() {
        AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
        if (am == null) return;
        long triggerAt = System.currentTimeMillis() + SLEEP_HEARTBEAT_INTERVAL_MS;
        PendingIntent pendingIntent = getHeartbeatPendingIntent();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && am.canScheduleExactAlarms()) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent);
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent);
        }
    }

    /** Wird vom HeartbeatReceiver ausgelöst – hält die MediaSession im Doze-Mode aktiv. */
    private void handleHeartbeat() {
        LogManager lm = LogManager.getInstance(this);
        if (isPlaying || isMeditating()) {
            lm.log(TAG, "Heartbeat empfangen – übersprungen (isPlaying=" + isPlaying
                    + " isMeditating=" + isMeditating() + ")");
            return;
        }
        boolean sessionActive = mediaSession != null && mediaSession.isActive();
        lm.log(TAG, "Heartbeat: MediaSession auffrischen"
                + " | sessionActive-vorher=" + sessionActive
                + " | currentTrack=" + (currentTrack != null ? currentTrack.title : "null")
                + " | mediaPlayer=" + (mediaPlayer != null ? "vorhanden" : "null")
                + " | wakeLock=" + (serviceWakeLock != null && serviceWakeLock.isHeld()));
        if (mediaSession != null) {
            mediaSession.setActive(true);
            updatePlaybackState(PlaybackStateCompat.STATE_PAUSED);
        }
        scheduleHeartbeatAlarm();
        lm.log(TAG, "Heartbeat: nächster Alarm in " + SLEEP_HEARTBEAT_INTERVAL_MS / 1000 + "s geplant");
    }

    private void showNotification() {
        String title = currentTrack != null ? currentTrack.title : "SleepPlayer";
        Notification notification = NotificationHelper.buildNotification(
                this, mediaSession, title, isPlaying);
        startForeground(NotificationHelper.NOTIFICATION_ID, notification);
    }

    /**
     * Zeigt die "Schlafmodus"-Notification und hält den Service im Foreground.     * Wird aufgerufen wenn der Sleep-Timer abläuft und Wiedergabe pausiert wurde.
     * Hält die MediaSession aktiv → Kopfhörer-Tasten weiterhin nutzbar.
     */
    private void showSleepModeNotification() {
        // MediaSession explizit re-aktivieren – nach langem Idle kann die System-Priorität sinken
        if (mediaSession != null) {
            mediaSession.setActive(true);
        }
        startSleepHeartbeat();
        String title = currentTrack != null ? currentTrack.title : "SleepPlayer";
        Notification notification = NotificationHelper.buildSleepNotification(
                this, mediaSession, title);
        // startForeground() hält den Service als Foreground-Service am Leben
        startForeground(NotificationHelper.NOTIFICATION_ID, notification);
        Log.d(TAG, "Sleep-Mode-Notification aktiv – Service bleibt im Foreground");
    }

    /**
     * Zeigt die Meditations-Notification und hält den Service im Foreground.
     */
    private void showMeditationNotification() {
        Notification notification = NotificationHelper.buildMeditationNotification(
                this, mediaSession,
                "Einatmen 4s · Halten 7s · Ausatmen 8s · Doppelklick = Ende");
        startForeground(NotificationHelper.NOTIFICATION_ID, notification);
        Log.d(TAG, "Meditations-Notification aktiv");
    }

    /** Acquiriert den Service-WakeLock mit 10-Minuten-Timeout (idempotent).
     *  Ein Timeout ist wichtig: ohne ihn kann es auf Android 10+ zu einem
     *  "WakeLock finalized while still held"-Crash kommen falls der Service
     *  unerwartet zerstört wird. */
    private void acquireServiceWakeLock() {
        if (serviceWakeLock != null && !serviceWakeLock.isHeld()) {
            // Timeout: 10 Minuten. Der Lock wird in stopPlayback() / releaseServiceWakeLock()
            // vorher freigegeben; der Timeout ist nur die letzte Absicherung.
            serviceWakeLock.acquire(10 * 60 * 1000L);
            Log.d(TAG, "Service-WakeLock acquired (10-min timeout)"
                    + " | isPlaying=" + isPlaying
                    + " | timerRunning=" + isTimerRunning);
        }
    }

    /** Gibt den Service-WakeLock frei (idempotent). */
    private void releaseServiceWakeLock() {
        if (serviceWakeLock != null && serviceWakeLock.isHeld()) {
            serviceWakeLock.release();
            Log.d(TAG, "Service-WakeLock released");
        }
    }

    /**
     * Berechnet die effektive Lautstärke unter Berücksichtigung des Track-Gains
     * und der Stummschalt-Einstellung für das aktuell aktive Ausgabegerät.
     * Ergebnis ist immer im Bereich [0.0, 1.0].
     */
    private float effectiveVolume(float base) {
        if (isCurrentOutputSuppressed()) {
            return 0.0f;
        }
        return Math.max(0.0f, Math.min(1.0f, base * currentTrackGain));
    }

    /** Gibt zurück ob das aktuell aktive Audio-Ausgabegerät laut Einstellungen stummgeschaltet ist. */
    private boolean isCurrentOutputSuppressed() {
        AudioOutputHelper.OutputType type = AudioOutputHelper.detect(audioManager).type;
        return prefsManager.isOutputSuppressed(type);
    }

    /**
     * Wird aufgerufen wenn sich die verfügbaren Audio-Ausgabegeräte ändern
     * (Kopfhörer ab-/angesteckt, Bluetooth ver-/entbunden) – auch im Sleep-Mode.
     * Wendet die Stummschalt-Regel sofort auf den laufenden Player an, statt
     * erst beim nächsten Play/Pause-Tastendruck.
     */
    private void onAudioRouteChanged() {
        AudioOutputHelper.Result route = AudioOutputHelper.detect(audioManager);
        boolean suppressed = prefsManager.isOutputSuppressed(route.type);
        float vol = effectiveVolume(currentVolume);
        LogManager.getInstance(this).log(TAG, "Audio-Route geändert: " + route.type
                + " | device=" + (route.device != null ? route.device.getProductName() : "null")
                + " | suppressed=" + suppressed
                + " | effectiveVol=" + String.format("%.3f", vol)
                + " | isPlaying=" + isPlaying
                + " | isMeditating=" + isMeditating());
        if (mediaPlayer != null) {
            mediaPlayer.setVolume(vol, vol);
        }
    }

    /**
     * Erzwingt das Routing auf das aktuell erkannte Wired/Bluetooth-Gerät, statt sich
     * auf die automatische Geräte-Auswahl von Android zu verlassen ("reactivate"-Workaround).
     * Hintergrund: nach langem Doze-Schlaf wurde beobachtet, dass die Wiedergabe trotz
     * angestecktem Kopfhörer auf den Lautsprecher ausweicht. setPreferredDevice() bindet
     * den Player explizit an das zum Start-Zeitpunkt erkannte Gerät.
     */
    private void applyPreferredOutputDevice(MediaPlayer player) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.M) {
            return;
        }
        AudioOutputHelper.Result route = AudioOutputHelper.detect(audioManager);
        boolean ok = player.setPreferredDevice(route.device);
        LogManager.getInstance(this).log(TAG, "Preferred Device: " + route.type
                + (route.device != null ? " (" + route.device.getProductName() + ")" : " (Standard)")
                + " gesetzt=" + ok);
    }


    /** Gibt den NormalizationStore zurück (für die Activity). */
    public NormalizationStore getNormalizationStore() {
        return normalizationStore;
    }

    /**
     * Aktualisiert den Kompressor – Stub für Kompatibilität mit Settings-Dialog.
     * DynamicsProcessing wurde entfernt (verursachte Knackser + Audio-Mute auf diesem Gerät).
     */
    public void updateCompressor() {
        Log.d(TAG, "updateCompressor: DynamicsProcessing nicht aktiv");
    }
}

