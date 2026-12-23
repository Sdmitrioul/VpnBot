# A "fresh server" for setup-wireguard-test.sh: systemd and sshd, without WireGuard and iptables
ARG BASE=ubuntu:24.04
FROM ${BASE}
ENV DEBIAN_FRONTEND=noninteractive
RUN apt-get -qq update && apt-get -qq -y install --no-install-recommends \
        systemd systemd-sysv dbus openssh-server iproute2 procps kmod tcpdump > /dev/null \
    && ssh-keygen -A && systemctl enable ssh && systemctl mask systemd-resolved systemd-networkd
STOPSIGNAL SIGRTMIN+3
CMD ["/sbin/init"]
