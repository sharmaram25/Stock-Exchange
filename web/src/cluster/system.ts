import { useSyncExternalStore } from 'react'
import { backend } from '#backend'
import { api, type SystemStatus } from '../api'
import { type ClusterState, EMPTY, fromLeader, observe } from './cluster'

const EVERY = 1_000
/** A failed request or two is what an election looks like from here. */
let status: SystemStatus | null = null
let cluster: ClusterState = EMPTY
let timer = 0
const listeners = new Set<() => void>()

/** Asks the exchange about itself while anyone is watching. */
async function load() {
  try {
    status = await api.system()
    if (!backend.cluster && status.cluster) {
      const { leader, term } = status.cluster
      cluster = observe(cluster, fromLeader(status.cluster), leader, term, Date.now())
    }
  } catch {
    if (cluster.machines.length > 0) {
      const machines = cluster.machines.map((machine) => ({ ...machine, running: machine.running && machine.id !== cluster.leader }))
      cluster = observe(cluster, machines, 0, cluster.term, Date.now())
    }
  }
  listeners.forEach((listener) => listener())
}

function subscribe(listener: () => void) {
  if (listeners.size === 0) {
    void load()
    timer = window.setInterval(load, EVERY)
  }
  listeners.add(listener)
  return () => {
    listeners.delete(listener)
    if (listeners.size === 0) clearInterval(timer)
  }
}

export const useSystem = () => useSyncExternalStore(subscribe, () => status)

const polled = { subscribe, getState: () => cluster }
const { subscribe: subscribeCluster, getState } = backend.cluster ?? polled
export const useCluster = () => useSyncExternalStore(subscribeCluster, getState)
