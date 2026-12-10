# Copyright the original author or authors. Licensed under the Apache License, Version 2.0.
ARG LOCALSTACK_SOURCE
FROM ${LOCALSTACK_SOURCE}
COPY package.json package-lock.json /usr/lib/localstack/kinesis-local/0.5.2/
RUN npm ci --prefix /usr/lib/localstack/kinesis-local/0.5.2 --ignore-scripts --no-audit --no-fund \
    && /opt/code/localstack/.venv/bin/python -c 'from localstack.services.kinesis.packages import kinesismock_package; assert kinesismock_package.get_installer().is_installed()' \
    && npm cache clean --force
