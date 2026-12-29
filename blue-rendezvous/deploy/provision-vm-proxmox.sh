#!/usr/bin/env bash
# provision-vm-proxmox.sh — Aprovisiona el "Nodo Demo Público" como VM QEMU.
#
# CORRE EN EL HOST PROXMOX (no dentro de la VM). Usa la CLI `qm` para crear una
# VM ligera Debian 12 cloud-image con cloud-init, lista para que luego ejecutes
# DENTRO de ella `bootstrap-demo-vm.sh` (coturn + rendezvous + Caddy + portal).
#
# SEGURIDAD POR DISEÑO: por defecto va en DRY-RUN. SOLO imprime los comandos `qm`
# que ejecutaría; NO toca nada. Revísalos y, cuando estés conforme, relanza con
# --apply. Así cumplimos "revisar antes de lanzar por SSH".
#
# Uso:
#   ./provision-vm-proxmox.sh                      # DRY-RUN: imprime el plan
#   ./provision-vm-proxmox.sh --apply              # ejecuta de verdad
#   VMID=9001 STORAGE=local-lvm BRIDGE=vmbr0 ./provision-vm-proxmox.sh --apply
#
set -euo pipefail

# ── Parámetros (sobre-escribibles por entorno) ───────────────────────────────
VMID="${VMID:-9001}"                       # id libre en el cluster
VMNAME="${VMNAME:-blue-demo}"
CORES="${CORES:-2}"
MEMORY="${MEMORY:-2048}"                    # MB. 2 GB sobra para rendezvous+coturn+caddy
DISK_GB="${DISK_GB:-20}"
BRIDGE="${BRIDGE:-vmbr0}"                   # puente de red de Proxmox
STORAGE="${STORAGE:-local-lvm}"            # almacenamiento de discos de VM
SNIPPET_STORAGE="${SNIPPET_STORAGE:-local}" # almacenamiento que soporta 'snippets' (cloud-init custom)
CIUSER="${CIUSER:-blue}"                    # usuario cloud-init
SSHKEYS="${SSHKEYS:-$HOME/.ssh/authorized_keys}" # llaves públicas que entran a la VM
# Red: por defecto DHCP. Para IP estática:  IPCONFIG="ip=203.0.113.10/24,gw=203.0.113.1"
IPCONFIG="${IPCONFIG:-ip=dhcp}"
NAMESERVER="${NAMESERVER:-1.1.1.1}"

# Imagen cloud oficial Debian 12 (genericcloud, sin drivers de nube de más).
IMG_URL="${IMG_URL:-https://cloud.debian.org/images/cloud/bookworm/latest/debian-12-genericcloud-amd64.qcow2}"
IMG_CACHE="${IMG_CACHE:-/var/lib/vz/template/iso/debian-12-genericcloud-amd64.qcow2}"

# ── Modo de ejecución ────────────────────────────────────────────────────────
APPLY=0
[[ "${1:-}" == "--apply" ]] && APPLY=1

run() {
    # Imprime SIEMPRE el comando; lo ejecuta SOLO con --apply.
    echo "  + $*"
    if [[ "${APPLY}" == "1" ]]; then
        "$@"
    fi
}

echo "═══════════════════════════════════════════════════════════════════════"
echo " Blue Demo · aprovisionamiento de VM en Proxmox"
echo "   VMID=${VMID}  nombre=${VMNAME}  ${CORES} vCPU / ${MEMORY} MB / ${DISK_GB} GB"
echo "   bridge=${BRIDGE}  storage=${STORAGE}  ip=${IPCONFIG}"
echo "   modo=$([[ ${APPLY} == 1 ]] && echo APPLY || echo DRY-RUN)"
echo "═══════════════════════════════════════════════════════════════════════"

# ── Pre-chequeos (solo informativos en dry-run) ──────────────────────────────
if ! command -v qm >/dev/null 2>&1; then
    echo "AVISO: 'qm' no está en PATH — este script debe correr en el HOST Proxmox." >&2
    [[ "${APPLY}" == "1" ]] && { echo "ABORTO: --apply sin qm disponible." >&2; exit 1; }
fi
if [[ "${APPLY}" == "1" ]] && qm status "${VMID}" >/dev/null 2>&1; then
    echo "ABORTO: el VMID ${VMID} ya existe. Elige otro o bórralo a mano." >&2
    exit 1
fi
if [[ ! -f "${SSHKEYS}" ]]; then
    echo "AVISO: no encuentro llaves SSH en ${SSHKEYS}; pásalas con SSHKEYS=/ruta." >&2
fi

# ── 1. Descarga (cacheada) de la imagen cloud ────────────────────────────────
echo "==> 1. Imagen cloud Debian 12"
if [[ -f "${IMG_CACHE}" ]]; then
    echo "  (ya cacheada en ${IMG_CACHE})"
else
    run wget -O "${IMG_CACHE}" "${IMG_URL}"
fi

# ── 2. Crear la VM (q35 + virtio + agente QEMU) ──────────────────────────────
echo "==> 2. Crear VM"
run qm create "${VMID}" \
    --name "${VMNAME}" \
    --memory "${MEMORY}" \
    --cores "${CORES}" \
    --cpu host \
    --machine q35 \
    --ostype l26 \
    --scsihw virtio-scsi-single \
    --net0 "virtio,bridge=${BRIDGE}" \
    --agent enabled=1

# ── 3. Importar el disco y engancharlo ───────────────────────────────────────
echo "==> 3. Disco del sistema"
run qm importdisk "${VMID}" "${IMG_CACHE}" "${STORAGE}"
run qm set "${VMID}" --scsi0 "${STORAGE}:vm-${VMID}-disk-0,discard=on,ssd=1"
run qm set "${VMID}" --boot order=scsi0
run qm disk resize "${VMID}" scsi0 "${DISK_GB}G"

# ── 4. Cloud-init: usuario, llaves, red, DNS ─────────────────────────────────
echo "==> 4. Cloud-init"
run qm set "${VMID}" --ide2 "${STORAGE}:cloudinit"
run qm set "${VMID}" --ciuser "${CIUSER}"
[[ -f "${SSHKEYS}" ]] && run qm set "${VMID}" --sshkeys "${SSHKEYS}"
run qm set "${VMID}" --ipconfig0 "${IPCONFIG}"
run qm set "${VMID}" --nameserver "${NAMESERVER}"
# Consola serie (las cloud-images Debian la usan por defecto).
run qm set "${VMID}" --serial0 socket --vga serial0
run qm cloudinit update "${VMID}"

# ── 5. Arrancar ──────────────────────────────────────────────────────────────
echo "==> 5. Arrancar la VM"
run qm start "${VMID}"

cat <<EOF

═══════════════════════════════════════════════════════════════════════
 $([[ ${APPLY} == 1 ]] && echo "VM creada." || echo "DRY-RUN: nada se ejecutó. Relanza con --apply para aplicar.")

 SIGUIENTES PASOS (manuales, tras revisar):
   1. Averigua la IP:   qm guest cmd ${VMID} network-get-interfaces   (o tu DHCP/consola)
   2. Apunta el DNS (A/AAAA) de tu dominio del portal y del subdominio rtc a esa IP.
   3. Entra por SSH:    ssh ${CIUSER}@<IP_DE_LA_VM>
   4. Copia el deploy/ a la VM y corre DENTRO:
        sudo ./bootstrap-demo-vm.sh <portal.dominio> <rtc.dominio>
   5. Sube el binario release del rendezvous y los artefactos de descarga.

 RED — abre en el firewall del HOST/VM SOLO:
   22/tcp   (SSH, idealmente restringido a TU IP)
   80/tcp   (ACME HTTP-01 de Caddy + redirección a HTTPS)
   443/tcp  (portal + WSS /rtc)
   3478/udp+tcp, 5349/tcp           (STUN/TURN)
   49152-65535/udp                  (rango de relevo de coturn)
═══════════════════════════════════════════════════════════════════════
EOF
