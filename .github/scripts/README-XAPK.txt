Oreshnik final XAPK is split into numbered files to fit GitHub's per-release-asset size limit.
Download ALL Oreshnik-ubuntu-runtime.xapk.partNN files, XAPK-SHA256SUMS, and one assembler script into the same folder.
Linux, macOS or WSL: chmod +x assemble-xapk.sh && ./assemble-xapk.sh
Windows PowerShell: .\\assemble-xapk.ps1
The assembler joins the exact original bytes and verifies the final XAPK SHA-256 before keeping the output.
