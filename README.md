# Nata Archivos

Explorador de archivos libre para Android, para el móvil y para tus servidores **Samba** (SMB 2 y 3).
Forma parte de las apps **Nata** de [De098](https://github.com/De098).

## Qué hace

- **Samba**: SMB 2.0.2 a 3.1.1 con cifrado (automático o versión fija), lista de carpetas compartidas, búsqueda de servidores en la red de casa, dos direcciones por servidor (casa y fuera, p. ej. Tailscale), despertar el servidor con Wake on LAN.
- **Sin descargar antes**: vídeos y música del servidor se abren en tu reproductor a trozos (se puede adelantar); otras apps pueden editar archivos del servidor y guardar directamente.
- **Copias** en segundo plano con barra de progreso, entre el móvil y el servidor en cualquier sentido; dentro del mismo servidor las hace el propio servidor.
- **Archivos del móvil**: memoria interna, SD y USB; copiar, mover, borrar, renombrar, ZIP (comprimir y extraer), buscar, favoritos, lista o cuadrícula.
- **Visores**: fotos (deslizar y pellizcar) y texto (con edición).
- **«Guardar en…»**: comparte desde cualquier app y elige una carpeta del móvil o del servidor.

## Permisos

- *Acceso a todos los archivos*: para ver y cambiar los archivos del móvil (los servidores funcionan sin él).
- *Red*: solo para hablar con los servidores que añades. Nada sale a internet.
- *Avisos y servicio en primer plano*: la barra de progreso de las copias.
- *Instalar apps*: abrir un `.apk` lo instala (Android pregunta antes).

## Licencia

GPL-3.0. Usa [smbj](https://github.com/hierynomus/smbj) (Apache 2.0), [dcerpc](https://github.com/rapid7/smbj-rpc) de Rapid7 (BSD-3), [Bouncy Castle](https://www.bouncycastle.org/) (MIT) y la letra [Nunito](https://fonts.google.com/specimen/Nunito) (OFL).
