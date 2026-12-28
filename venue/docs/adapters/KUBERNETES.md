# Kubernetes adapter

The optional `kubernetes` adapter (module `covia-kubernetes`) lets agents
inspect and manage workloads on Kubernetes clusters the operator declares. Its
settings, operations, authority and refusals are in
[CONFIG.md](../CONFIG.md#kubernetes-covia-kubernetes), and its abilities in
[UCAN.md](../UCAN.md). Running a venue itself on a cluster, which an agent can
do with these operations, is in
[deploy/kubernetes](../../../deploy/kubernetes/README.md). This document is the
adapter's design: the choices behind those, and what it leaves out.

## What it does

Agents do kubectl's everyday work through thirteen operations: find what a
cluster serves (`clusters`, `resources`), survey what it runs and what is
wrong in it (`overview`, `health`), read it (`get`, `list`, `logs`), change
it (`apply`, `delete`), run workloads (`scale`, `restart`), wait for a
change to take effect (`wait`) and put credentials into it (`secret`). It is
not the whole Kubernetes API: most other changes are a manifest given to
`apply`.

## Design

- **The operator's account is the ceiling, and grants divide it.** The venue
  connects with credentials the operator gives it, from a kubeconfig or the
  venue pod's service account, never with a caller's. Kubernetes RBAC on that
  account decides what the venue may do. Covia grants decide which principals
  share it and how far: a cluster has an owner, and `kubernetes/read` or
  `kubernetes/write` apply to the whole cluster or one namespace, within the
  cluster's namespace allow-list. Covia does not keep a copy of RBAC: the
  cluster already enforces it, and two copies would drift. Each request is
  also an outbound HTTP call that the caller's authority must allow, as for
  any other endpoint ([OUTBOUND.md](../OUTBOUND.md)).
- **One generic client, driven by discovery.** The official Java client
  supplies authentication (certificates, tokens, exec plugins and their
  refresh, in-cluster service accounts). Requests are plain JSON on the REST
  API, not the client's generated models, and the kinds come from the
  cluster's API discovery, so custom resources work as built-in kinds do.
- **Connections are made on first use.** A cluster that cannot be reached or
  authenticated to fails its own calls, and `clusters` says why; it never
  stops the venue starting.
- **Input and output are shaped for a model.**
  - Input is read forgivingly: kinds named as kubectl names them, a name
    carrying its kind, common alternative field names, numbers as strings. A
    field an operation does not take, or a kind the cluster does not serve, is
    refused with what would work instead, so a misspelling never silently
    does nothing.
  - Lists are the server's own table, the columns `kubectl get` prints, which
    costs a model far less context than full objects.
  - Objects come back without the server's bookkeeping (`managedFields`,
    kubectl's last-applied copy), and a Secret's values are replaced by their
    sizes wherever a Secret is returned.
  - A refusal says what was attempted and why in the venue's words, then what
    the cluster said. Its type follows the cluster's status, so an agent can
    tell its own mistake from a refusal or an outage.
- **Changes are server-side apply.** `apply` sends the state a caller
  declares, under field manager `covia`, and the API server merges it and
  records who owns each field. An agent's change sits alongside kubectl, Helm
  and controllers instead of replacing their objects, and a field another
  manager owns is a conflict, which `force` takes over only when the caller
  means to. What the server owns is stripped before sending, so an object read
  with `get` can be edited and applied back. Every object in a manifest is
  resolved and authorised before any is sent. Kubernetes has no transactions,
  so a failure part-way reports what was applied and what was not.
- **Records keep no manifest.** One may hold a Secret, or a password in another
  object, so the job's record shows it as `HIDDEN`, and an error about text that
  can't be read gives the place, not the text. The output names each object applied.
- **A manifest is everything `apply` declares.** A field `covia` applied
  before and a later manifest leaves out is removed, unless another manager
  also owns it. Changing one field therefore means editing what `get`
  returned and applying it back, never applying a fragment. That is why
  scaling and restarting are operations of their own: each is an update
  under its own field manager (`covia-scale`, `covia-restart`), so a replica
  count or restart stamp is never part of what `apply` owns. A manifest that
  leaves `replicas` out keeps the scaled count, and one that sets it to
  something else is a conflict, as it would be with `kubectl scale`.
- **Waiting is a watch, not polling.** `wait` reads the object, then watches
  it from that version and judges each change as `kubectl rollout status`
  does, so the caller makes one request and gets one answer when the rollout
  completes, or when its timeout (at most an hour) runs out. Each watch lasts under the client's read
  timeout and a longer wait watches again. A wait that fails or times out says
  which of a workload's pods are not ready and why, because "not ready" alone
  would leave an agent three more calls to make.
- **Review reads state, as Kubernetes' controllers do.** `overview` and
  `health` share one survey: every list the caller may read, read to its end
  and judged object by object. Controllers work from state rather than from
  a stream of changes, because events are best-effort: rate-limited, merged
  and kept for about an hour. So `health` reports a fault on every call until
  it is fixed, and an agent reviewing on a schedule compares the findings
  with what it has already reported; `since` bounds only what is past,
  restarts and Warning events.
  - Something on its way to its desired state is in progress, not a problem,
    until Kubernetes' default progress deadline has passed.
  - Pods are judged with the workload that owns them, so one broken
    Deployment is one finding, with the pods that explain it.
  - A finding names its cause where the cluster's state shows it, such as the
    workload scaled to 0 behind a Service with no endpoints, so an agent's
    next call is the fix or the one log it needs.
  - What has been made good is not reported: a failed Job is kept as history,
    so it stops being a problem once its CronJob succeeds again.
  - A survey never reports what it could not read as healthy: each gap is
    named, with its reason.
  - `overview` adds what tells an agent new to a cluster how it is run: the
    API groups installed beyond Kubernetes' own, from the discovery the
    adapter already holds, and the field managers that write its workloads,
    from the cluster's own record of who owns each field. It sets what pods
    request beside what nodes offer, since a cluster that is full by requests
    refuses new pods however idle it is.
- **Skills carry the judgement; operations stay plain.** An operation's
  description says what it does and how it fails. The skill family says when
  to use which, in what order, and what a failure means for the next step:
  deploying, troubleshooting, monitoring, day-to-day operations, Secrets,
  networking and running a venue. General agents see one index line for the entry skill, a
  topic skill costs nothing until it is loaded, and each declares exactly the
  operations its body teaches, so loading it brings them in.
- **Secret values never pass through a model.** `secret` generates values in
  the venue, or copies the caller's own Covia secrets, straight into a Secret,
  and reports only each key's size and source. For an Ed25519 seed it also
  reports the DID the seed gives. A venue can read its `seed` from a mounted
  Secret
  ([deploy/kubernetes](../../../deploy/kubernetes/README.md#where-the-venues-identity-lives)),
  so an agent can deploy a venue whose identity it never sees.
  - The cluster is the only store. Nothing is kept in the venue, so there is
    one copy to rotate or revoke.
  - A caller may copy only their own secrets, because a value written to a
    Secret can be read back by anyone the cluster lets read it.
  - `secret` writes under its own field manager, `covia-secret`, so applying a
    manifest of the same Secret that leaves out a key does not remove it.
  - It never overwrites a change made after it read the Secret: a new Secret
    is a create that fails if one now exists, and an existing one is an apply
    conditional on the version it read.

## Limits and open questions

- **One account for every caller.** The venue's jobs record which principal
  made each call, but the cluster's audit log shows only the venue's account.
  Kubernetes impersonation could carry the principal through to RBAC and the
  audit log. It would need a mapping from principals to Kubernetes users, and
  RBAC for each.
- **Writing to a namespace reaches its Secrets.** A caller who may create pods
  in a namespace may mount any Secret there. Grants cannot narrow that; only a
  narrower account can ([CONFIG.md](../CONFIG.md#kubernetes-covia-kubernetes)).
- **No rollback, node maintenance or access check.** Rolling a Deployment
  back to an earlier revision, draining a node within its
  PodDisruptionBudgets, and asking whether an action is allowed before trying
  it (`kubectl auth can-i`) have no operations. An agent re-applies an
  earlier manifest to roll back; the other two need requests that `apply`
  cannot make.
- **Review is a call.** Nothing in the adapter watches a cluster between
  calls, so an agent learns of a fault at its next review, which the
  monitoring skill teaches it to schedule for itself, or from an Alertmanager
  that sends its alerts to the agent's A2A endpoint
  ([CONFIG.md](../CONFIG.md#kubernetes-covia-kubernetes)). The adapter has no
  alert receiver of its own: that endpoint already authenticates the sender
  and hands an agent a task. `health` judges built-in
  kinds only, since each custom kind would cost another list; `overview` shows
  which are installed, and `list` and `wait` read them. Nor does it judge
  load: `list` reads the CPU and memory in use now as `NodeMetrics` and
  `PodMetrics` where the cluster runs metrics-server, but trends, latency and
  error rates live in a monitoring system, which no operation reads.
- **A grant on one namespace is found only by naming it.** Whether a caller
  may read a namespace is asked of one namespace at a time, so a caller whose
  only grant is on a namespace that is neither the default nor allow-listed
  must name it. `clusters` and a review of everything would otherwise have to
  list the cluster's namespaces for a caller not yet known to hold any grant.
- **No exec, attach or port-forward.** An operation is one request with one
  answer, so there is no interactive session or tunnel into a pod, and `logs`
  returns a snapshot rather than a stream.
