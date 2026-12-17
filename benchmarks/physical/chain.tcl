read_liberty tutorial.lib
read_verilog chain.v
link_design chain
read_sdc chain.sdc
check_setup -verbose
report_checks -from [get_ports A] -to [get_ports Y] -path_delay max -digits 6
report_worst_slack -max -digits 6
puts "EH_STA_COMPLETE"
exit
