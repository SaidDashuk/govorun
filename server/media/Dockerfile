FROM composer@sha256:5b2137f112f939a92788ceb5e55f54859d9dbf467a44037cf7760bdda949f365 AS vendor
WORKDIR /srv
RUN composer require --no-interaction --no-plugins --no-scripts --update-no-dev --prefer-dist workerman/workerman:5.2.4
FROM php@sha256:6af812ec8035623727a7a9bfa41c6e8838e93dcad82e9119f33d9da130c5a472
RUN docker-php-ext-install pcntl
WORKDIR /srv
COPY --from=vendor /srv/vendor /srv/vendor
COPY gateway.php /srv/gateway.php
USER 65534:65534
CMD ["php","gateway.php","start"]
