//! App-private Arti streams. Java supplies one end of an already-connected pair.
//! There is no SOCKS service and destination names never reach the system resolver.
use arti_client::config::TorClientConfigBuilder;
use arti_client::{BootstrapBehavior, ErrorKind, HasKind, IsolationToken, StreamPrefs, TorClient};
use jni::{
    errors::LogErrorAndDefault,
    objects::{JClass, JString},
    EnvUnowned,
};
use std::{
    net::TcpStream,
    os::fd::BorrowedFd,
    panic::{catch_unwind, AssertUnwindSafe},
    path::PathBuf,
    sync::{mpsc, Arc, Mutex},
    time::Duration,
};
use tokio::{net::TcpStream as AsyncSocket, runtime::Runtime, sync::watch};
use tor_rtcompat::PreferredRuntime;

const OK: i32 = 0;
const UNAVAILABLE: i32 = 1;
const TIMEOUT: i32 = 2;
const RESOLUTION: i32 = 3;
const REFUSED: i32 = 4;
const CIRCUIT: i32 = 5;
const INTERNAL: i32 = 6;

struct Scope {
    epoch: i64,
    token: IsolationToken,
    stop: watch::Sender<()>,
}
impl Scope {
    fn new(epoch: i64) -> Self {
        Self {
            epoch,
            token: IsolationToken::new(),
            stop: watch::channel(()).0,
        }
    }
}

struct Engine {
    client: Arc<TorClient<PreferredRuntime>>,
    scopes: [Scope; 2],
    stop: watch::Sender<()>,
    runtime: Runtime,
}
struct State {
    generation: i64,
    engine: Option<Engine>,
}
static STATE: Mutex<State> = Mutex::new(State {
    generation: 0,
    engine: None,
});

fn classify(err: arti_client::Error) -> i32 {
    match err.kind() {
        ErrorKind::RemoteHostNotFound
        | ErrorKind::RemoteHostResolutionFailed
        | ErrorKind::OnionServiceNotFound => RESOLUTION,
        ErrorKind::RemoteConnectionRefused
        | ErrorKind::ExitPolicyRejected
        | ErrorKind::ForbiddenStreamTarget => REFUSED,
        ErrorKind::RemoteNetworkTimeout | ErrorKind::TorNetworkTimeout | ErrorKind::ExitTimeout => {
            TIMEOUT
        }
        ErrorKind::BootstrapRequired | ErrorKind::LocalNetworkError => UNAVAILABLE,
        ErrorKind::FeatureDisabled | ErrorKind::InvalidStreamTarget => INTERNAL,
        _ => CIRCUIT,
    }
}

fn guarded(f: impl FnOnce() -> Result<(), i32>) -> i32 {
    catch_unwind(AssertUnwindSafe(f))
        .unwrap_or(Err(INTERNAL))
        .err()
        .unwrap_or(OK)
}

fn string(mut env: EnvUnowned<'_>, s: JString<'_>) -> Result<String, i32> {
    env.with_env(|e| s.try_to_string(e).map(Some))
        .resolve::<LogErrorAndDefault>()
        .ok_or(INTERNAL)
}

fn create(generation: i64, state_dir: PathBuf, cache_dir: PathBuf) -> Result<(), i32> {
    let mut state = STATE.lock().map_err(|_| INTERNAL)?;
    if generation <= state.generation || state.engine.is_some() {
        return Err(UNAVAILABLE);
    }
    state.generation = generation;
    let _ = rustls::crypto::ring::default_provider().install_default();
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .enable_all()
        .build()
        .map_err(|_| INTERNAL)?;
    let config = TorClientConfigBuilder::from_directories(state_dir, cache_dir)
        .build()
        .map_err(|_| INTERNAL)?;
    let client = runtime
        .block_on(async {
            TorClient::builder()
                .config(config)
                .bootstrap_behavior(BootstrapBehavior::Manual)
                .create_unbootstrapped_async()
                .await
        })
        .map_err(classify)?;
    let (stop, _) = watch::channel(());
    state.engine = Some(Engine {
        client,
        scopes: [Scope::new(0), Scope::new(0)],
        stop,
        runtime,
    });
    Ok(())
}

// The lock orders admission against retirement. Waiting for the result happens outside it.
// Dropping the sender on a task panic or runtime shutdown releases the JNI caller.
fn dispatch(
    generation: i64,
    submit: impl FnOnce(&Engine, mpsc::Sender<Result<(), i32>>),
) -> Result<(), i32> {
    let (tx, rx) = mpsc::channel();
    {
        let state = STATE.lock().map_err(|_| INTERNAL)?;
        if state.generation != generation {
            return Err(UNAVAILABLE);
        }
        submit(state.engine.as_ref().ok_or(UNAVAILABLE)?, tx);
    }
    match rx.recv() {
        Ok(result) => result,
        Err(_) => {
            let state = STATE.lock().map_err(|_| INTERNAL)?;
            Err(
                if state.generation == generation && state.engine.is_some() {
                    INTERNAL
                } else {
                    UNAVAILABLE
                },
            )
        }
    }
}

fn bootstrap(generation: i64) -> Result<(), i32> {
    use futures_util::StreamExt;

    dispatch(generation, |engine, reply| {
        let client = engine.client.clone();
        let mut stop = engine.stop.subscribe();
        engine.runtime.spawn(async move {
            let ready = async {
                let mut events = client.bootstrap_events();
                client.bootstrap().await.map_err(classify)?;
                // A cached directory can satisfy bootstrap with every guard offline.
                // Arti's own status also requires a usable Tor channel.
                if client.bootstrap_status().ready_for_traffic() {
                    return Ok(());
                }
                while let Some(status) = events.next().await {
                    if status.ready_for_traffic() {
                        return Ok(());
                    }
                }
                Err(UNAVAILABLE)
            };
            let result = tokio::select! {
                biased;
                _ = stop.changed() => Err(UNAVAILABLE),
                out = tokio::time::timeout(std::time::Duration::from_secs(120), ready) => out.unwrap_or(Err(TIMEOUT)),
            };
            let _ = reply.send(result);
        });
    })
}

// Keep the already-started Tor client across login. Retire only streams whose owner
// changed. Waiting for the last receiver ensures the old copy tasks have exited.
fn select_scopes(generation: i64, content: i64, wallet: i64) -> Result<(), i32> {
    let mut state = STATE.lock().map_err(|_| INTERNAL)?;
    if state.generation != generation {
        return Err(UNAVAILABLE);
    }
    let engine = state.engine.as_mut().ok_or(UNAVAILABLE)?;
    let [old_content, old_wallet] = engine.scopes.each_ref().map(|s| s.epoch);
    if content < old_content
        || wallet < old_wallet
        || (content > old_content && wallet == old_wallet)
    {
        return Err(UNAVAILABLE);
    }
    for (scope, next) in engine.scopes.iter_mut().zip([content, wallet]) {
        if scope.epoch != next {
            let previous = std::mem::replace(scope, Scope::new(next));
            let _ = previous.stop.send(());
            engine.runtime.block_on(previous.stop.closed());
        }
    }
    Ok(())
}

fn open(
    generation: i64,
    epoch: i64,
    wallet: bool,
    host: String,
    port: u16,
    fd: i32,
    deadline: Duration,
) -> Result<(), i32> {
    if fd < 0 || port == 0 || deadline.is_zero() {
        return Err(INTERNAL);
    }
    // SAFETY: Java holds its ParcelFileDescriptor open for this entire JNI call.
    let dup = unsafe { BorrowedFd::borrow_raw(fd) }
        .try_clone_to_owned()
        .map_err(|_| INTERNAL)?;
    let local = TcpStream::from(dup);
    local.set_nonblocking(true).map_err(|_| INTERNAL)?;
    dispatch(generation, |engine, reply| {
        let client = engine.client.clone();
        let mut stop = engine.stop.subscribe();
        let scope = &engine.scopes[usize::from(wallet)];
        if scope.epoch != epoch {
            let _ = reply.send(Err(UNAVAILABLE));
            return;
        }
        let mut retired = scope.stop.subscribe();
        let mut prefs = StreamPrefs::new();
        prefs.set_isolation(scope.token);
        engine.runtime.spawn(async move {
            let mut socket = match AsyncSocket::from_std(local) {
                Ok(s) => s,
                Err(_) => {
                    let _ = reply.send(Err(INTERNAL));
                    return;
                }
            };
            let mut first_byte = [0; 1];
            // OkHttp cannot send application bytes before connect() returns.
            // A readable peer here means cancellation/closure or a broken caller.
            let upstream = tokio::select! {
                biased;
                _ = stop.changed() => Err(UNAVAILABLE),
                _ = retired.changed() => Err(UNAVAILABLE),
                _ = socket.peek(&mut first_byte) => Err(UNAVAILABLE),
                _ = tokio::time::sleep(deadline) => Err(TIMEOUT),
                result = client.connect_with_prefs((host.as_str(), port), &prefs) => result.map_err(classify),
            };
            match upstream {
                Ok(mut stream) => {
                    if reply.send(Ok(())).is_err() {
                        return;
                    }
                    tokio::select! {
                        biased;
                        _ = stop.changed() => {},
                        _ = retired.changed() => {},
                        _ = tokio::io::copy_bidirectional(&mut socket, &mut stream) => {},
                    }
                }
                Err(reason) => {
                    let _ = reply.send(Err(reason));
                }
            }
        });
    })
}

fn stop(generation: i64) -> Result<(), i32> {
    let mut state = STATE.lock().map_err(|_| INTERNAL)?;
    if generation < state.generation {
        return Err(UNAVAILABLE);
    }
    state.generation = generation;
    let engine = state.engine.take();
    if let Some(engine) = &engine {
        let _ = engine.stop.send(());
    }
    drop(state);
    // The lifecycle owner serializes create/stop on an IO dispatcher. Closed-route
    // calls can fail immediately while the old runtime finishes its disk tasks.
    drop(engine);
    Ok(())
}

#[no_mangle]
pub extern "system" fn Java_com_unsilence_app_data_network_transport_ArtiNative_create(
    env: EnvUnowned,
    _: JClass,
    generation: i64,
    state: JString,
    cache: JString,
) -> i32 {
    guarded(|| {
        let mut env = env;
        let dirs: Option<(String, String)> = env
            .with_env(|e| -> jni::errors::Result<_> {
                Ok(Some((state.try_to_string(e)?, cache.try_to_string(e)?)))
            })
            .resolve::<LogErrorAndDefault>();
        let (state, cache) = dirs.ok_or(INTERNAL)?;
        create(generation, PathBuf::from(state), PathBuf::from(cache))
    })
}
#[no_mangle]
pub extern "system" fn Java_com_unsilence_app_data_network_transport_ArtiNative_bootstrap(
    _: EnvUnowned,
    _: JClass,
    generation: i64,
) -> i32 {
    guarded(|| bootstrap(generation))
}
#[no_mangle]
pub extern "system" fn Java_com_unsilence_app_data_network_transport_ArtiNative_selectScopes(
    _: EnvUnowned,
    _: JClass,
    generation: i64,
    content: i64,
    wallet: i64,
) -> i32 {
    guarded(|| select_scopes(generation, content, wallet))
}
#[no_mangle]
pub extern "system" fn Java_com_unsilence_app_data_network_transport_ArtiNative_open(
    env: EnvUnowned,
    _: JClass,
    generation: i64,
    epoch: i64,
    wallet: u8,
    host: JString,
    port: i32,
    fd: i32,
    timeout_ms: i32,
) -> i32 {
    guarded(|| {
        open(
            generation,
            epoch,
            wallet != 0,
            string(env, host)?,
            u16::try_from(port).map_err(|_| INTERNAL)?,
            fd,
            Duration::from_millis(u64::try_from(timeout_ms).map_err(|_| INTERNAL)?),
        )
    })
}
#[no_mangle]
pub extern "system" fn Java_com_unsilence_app_data_network_transport_ArtiNative_stop(
    _: EnvUnowned,
    _: JClass,
    generation: i64,
) -> i32 {
    guarded(|| stop(generation))
}
